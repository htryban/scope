// Reads a USB camera's video endpoint and puts the packets back together into frames.
//
// Android's USB API has no isochronous transfers, which is what nearly every USB camera uses for
// video, so this talks to the kernel (usbdevfs) through the file descriptor Android hands out.
// Everything else (descriptors, format negotiation, camera controls) is done in Kotlin.
//
// It also reads the "supercamera" family of scopes, which wraps JPEGs in its own packets instead of
// following the USB video standard.
//
// One thread only moves packets, so a slow decoder or a garbage collection never loses video. It
// shares three buffers with the reader: one being filled, the newest finished frame, one being read.

#define _GNU_SOURCE
#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "ScopeUsb", __VA_ARGS__)
#else
#include <stdio.h>
#define LOG(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

#define MAX_URBS 32
// 2 ms of high-speed USB per request, 16 ms queued. More is not better: on a Motorola razr fold (Qualcomm
// xHCI) everything stops without an error once 256 or more packets are queued. 128 and 160 run fine.
#define ISO_PACKETS 16
#define ISO_URBS 8
#define BULK_URBS 24
#define BULK_SIZE 16384

typedef struct {
    uint8_t *data;
    int len;
    int64_t time;
} Slot;

typedef struct {
    int fd, wake;
    int endpoint, iso, packet, payload_max;
    int exact;              // bytes in a raw frame; 0 for MJPEG, whose size varies
    int capacity;
    int vendor;             // supercamera packets instead of USB video payloads

    struct usbdevfs_urb *urbs[MAX_URBS + 1];
    int urb_count, inflight;

    // Frame being put together; only the pump thread touches this.
    int fid, broken_now, len, bulk_seen, bulk_skip;
    int64_t started;
    uint8_t head[12], tail[2];  // supercamera: header being collected, last picture bytes seen
    int have, left, video, pressed;

    pthread_t thread;
    int running;
    pthread_mutex_t lock;
    pthread_cond_t cond;
    // Guarded by lock.
    Slot slot[3];
    int filling, newest, reading, fresh, dead;
    int64_t good, broken, skipped, presses, packet_errors, transfers;
} Stream;

static int64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void begin_frame(Stream *s) {
    s->len = 0;
    s->broken_now = 0;
}

static void finish_frame(Stream *s) {
    uint8_t *d = s->slot[s->filling].data;
    int ok = !s->broken_now;
    if (s->len == 0) {
        begin_frame(s);
        return;
    }
    if (s->exact) {
        ok = ok && s->len == s->exact;
    } else if (ok) {
        // A whole JPEG, without the padding some cameras add behind it.
        int end = s->len;
        while (end >= 4 && !(d[end - 2] == 0xFF && d[end - 1] == 0xD9)) end--;
        ok = end >= 4 && d[0] == 0xFF && d[1] == 0xD8;
        if (ok) s->len = end;
    }
    pthread_mutex_lock(&s->lock);
    if (ok) {
        s->slot[s->filling].len = s->len;
        s->slot[s->filling].time = s->started;
        int t = s->newest;
        s->newest = s->filling;
        s->filling = t;
        if (s->fresh) s->skipped++;
        s->fresh = 1;
        s->good++;
        pthread_cond_signal(&s->cond);
    } else {
        s->broken++;
    }
    pthread_mutex_unlock(&s->lock);
    begin_frame(s);
}

static void append(Stream *s, const uint8_t *p, int n) {
    if (n <= 0) return;
    if (s->len + n > s->capacity) {
        s->broken_now = 1;
        n = s->capacity - s->len;
        if (n <= 0) return;
    }
    if (s->len == 0) s->started = now_ns();
    memcpy(s->slot[s->filling].data + s->len, p, n);
    s->len += n;
}

// Start of a payload: header, then picture data. Returns 0 if it makes no sense.
static int payload_start(Stream *s, const uint8_t *p, int n) {
    if (n < 2 || p[0] < 2 || p[0] > n) {
        s->broken_now = 1;
        return 0;
    }
    int fid = p[1] & 1;
    if (s->fid >= 0 && fid != s->fid) finish_frame(s);   // the camera moved on to the next frame
    s->fid = fid;
    if (p[1] & 0x40) s->broken_now = 1;
    append(s, p + p[0], n - p[0]);
    return 1;
}

static void iso_packet(Stream *s, const uint8_t *p, int n) {
    if (n > 0 && payload_start(s, p, n) && (p[1] & 2)) finish_frame(s);
}

// A bulk payload can span several requests. It ends with a short one or at its negotiated size.
static void bulk_chunk(Stream *s, const uint8_t *p, int n, int size, int *eof) {
    if (s->bulk_seen == 0) {
        if (n == 0) return;
        s->bulk_skip = !payload_start(s, p, n);
        *eof = n >= 2 && (p[1] & 2);
    } else if (!s->bulk_skip) {
        append(s, p, n);
    }
    s->bulk_seen += n;
    if (n < size || s->bulk_seen >= s->payload_max) {
        if (*eof && !s->bulk_skip) finish_frame(s);
        s->bulk_seen = 0;
        *eof = 0;
    }
}

static void count_press(Stream *s) {
    pthread_mutex_lock(&s->lock);
    s->presses++;
    pthread_cond_signal(&s->cond);
    pthread_mutex_unlock(&s->lock);
}

// Supercamera: a byte stream of packets, whatever the USB transfers look like.
//   aa bb, type, length (16 bits), then `length` bytes: frame number, lens, flags, 4 bytes tilt, JPEG data
static void vendor_bytes(Stream *s, const uint8_t *p, int n) {
    while (n > 0) {
        if (s->left > 0) {
            int k = n < s->left ? n : s->left;
            if (s->video) {
                append(s, p, k);
                if (k >= 2) s->tail[0] = p[k - 2];
                else s->tail[0] = s->tail[1];
                s->tail[1] = p[k - 1];
            }
            p += k; n -= k; s->left -= k;
            if (s->left == 0 && s->video && s->tail[0] == 0xFF && s->tail[1] == 0xD9) finish_frame(s);
            continue;
        }
        uint8_t b = *p++;
        n--;
        if ((s->have == 0 && b != 0xAA) || (s->have == 1 && b != 0xBB)) {
            // Out of step: bytes are missing from the picture.
            if (s->len > 0) s->broken_now = 1;
            s->have = s->have == 1 && b == 0xAA;
            continue;
        }
        s->head[s->have++] = b;
        int type = s->head[2], length = s->head[3] | s->head[4] << 8;
        if (s->have == 5) {
            // 0b is also the short answer to a command.
            s->video = (type == 7 || type == 10 || type == 11) && length > 16;
            if (length > 16384) s->have = 0;
            else if (!s->video) { s->left = length; s->have = 0; }
        } else if (s->have == 12) {
            s->have = 0;
            s->left = length - 7;
            s->tail[0] = s->tail[1] = 0;
            if (s->fid != s->head[5]) {
                if (s->fid >= 0 && s->len > 0) finish_frame(s);
                else begin_frame(s);
                s->fid = s->head[5];
            }
            int pressed = s->head[7] & 2;
            if (pressed && !s->pressed) count_press(s);
            s->pressed = pressed;
        }
    }
}

static struct usbdevfs_urb *new_urb(int type, int endpoint, int size, int packets) {
    struct usbdevfs_urb *u = calloc(1, sizeof(*u) + packets * sizeof(struct usbdevfs_iso_packet_desc));
    if (!u) return NULL;
    u->buffer = malloc(size);
    if (!u->buffer) {
        free(u);
        return NULL;
    }
    u->type = type;
    u->endpoint = endpoint;
    u->buffer_length = size;
    u->number_of_packets = packets;
    if (type == USBDEVFS_URB_TYPE_ISO) u->flags = USBDEVFS_URB_ISO_ASAP;
    return u;
}

static int submit(Stream *s, struct usbdevfs_urb *u) {
    for (int i = 0; u->type == USBDEVFS_URB_TYPE_ISO && i < u->number_of_packets; i++)
        u->iso_frame_desc[i].length = s->packet;
    if (ioctl(s->fd, USBDEVFS_SUBMITURB, u) < 0) return -errno;
    s->inflight++;
    return 0;
}

static void drop_urb(Stream *s, int i) {
    free(s->urbs[i]->buffer);
    free(s->urbs[i]);
    s->urbs[i] = NULL;
}

static int submit_all(Stream *s, int iso_packets) {
    int packets = s->iso ? iso_packets : 0, want = s->iso ? ISO_URBS : BULK_URBS;
    // Supercamera sends short packets all the time, so many small requests beat a few big ones.
    if (s->vendor) want = MAX_URBS;
    int size = s->payload_max > 0 && s->payload_max < BULK_SIZE ? s->payload_max : BULK_SIZE;
    if (!s->iso) size = (size + s->packet - 1) / s->packet * s->packet;
    int e = 0;
    while (s->urb_count < want) {
        struct usbdevfs_urb *u = s->iso
            ? new_urb(USBDEVFS_URB_TYPE_ISO, s->endpoint, packets * s->packet, packets)
            : new_urb(USBDEVFS_URB_TYPE_BULK, s->endpoint, size, 0);
        if (!u) return -ENOMEM;
        s->urbs[s->urb_count++] = u;
        e = submit(s, u);
        if (e) {
            drop_urb(s, --s->urb_count);
            break;
        }
    }
    LOG("%d requests queued, endpoint %02x, packet %d, %d packets each, result %d", s->urb_count, s->endpoint, s->packet, packets, e);
    return s->urb_count >= 4 ? 0 : (e ? e : -EIO);
}

static void handle(Stream *s, struct usbdevfs_urb *u, int *eof) {
    if (u->type == USBDEVFS_URB_TYPE_INTERRUPT) {
        // Status packet from the video streaming interface: byte 2 = 0 is the button, byte 3 = pressed.
        const uint8_t *b = u->buffer;
        if (u->status == 0 && u->actual_length >= 4) {
            LOG("status packet %02x %02x %02x %02x", b[0], b[1], b[2], b[3]);
            if ((b[0] & 0xF) == 2 && b[2] == 0 && b[3] == 1) count_press(s);
        }
    } else if (u->type == USBDEVFS_URB_TYPE_ISO) {
        int errors = 0;
        for (int i = 0; i < u->number_of_packets; i++) {
            if ((int) u->iso_frame_desc[i].status != 0) {
                errors++;
                s->broken_now = 1;
                continue;
            }
            iso_packet(s, (uint8_t *) u->buffer + i * s->packet, u->iso_frame_desc[i].actual_length);
        }
        if (errors) {
            pthread_mutex_lock(&s->lock);
            s->packet_errors += errors;
            pthread_mutex_unlock(&s->lock);
        }
    } else if (u == s->urbs[MAX_URBS]) {
        // Supercamera's second channel looks for an iPhone. Unread, it stalls the video.
    } else if (s->vendor) {
        if (u->status == 0) vendor_bytes(s, u->buffer, u->actual_length);
        else s->broken_now = 1;
    } else if (u->status == 0) {
        bulk_chunk(s, u->buffer, u->actual_length, u->buffer_length, eof);
    } else {
        s->broken_now = 1;
        s->bulk_seen = 0;
    }
}

static void *pump(void *arg) {
    Stream *s = arg;
    int eof = 0, gone = 0;
    pthread_setname_np(pthread_self(), "scope-usb");
    setpriority(PRIO_PROCESS, 0, -16);
    struct pollfd p[2] = {{s->fd, POLLOUT, 0}, {s->wake, POLLIN, 0}};
    while (!gone) {
        if (poll(p, 2, 1000) < 0 && errno != EINTR) break;
        if (p[1].revents) break;
        if (!p[0].revents) continue;
        struct usbdevfs_urb *u = NULL;
        while (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &u) == 0) {
            s->inflight--;
            if (u != s->urbs[MAX_URBS]) __atomic_add_fetch(&s->transfers, 1, __ATOMIC_RELAXED);
            handle(s, u, &eof);
            if (u == s->urbs[MAX_URBS] && u->status != 0) continue;
            if (submit(s, u) == -ENODEV) gone = 1;
        }
        if (errno != EAGAIN && errno != EINTR) gone = 1;
        if (p[0].revents & POLLHUP) gone = 1;
    }
    for (int i = 0; i <= MAX_URBS; i++)
        if (s->urbs[i]) ioctl(s->fd, USBDEVFS_DISCARDURB, s->urbs[i]);
    int64_t limit = now_ns() + 1000000000LL;
    while (s->inflight > 0 && now_ns() < limit) {
        struct usbdevfs_urb *u = NULL;
        if (ioctl(s->fd, USBDEVFS_REAPURBNDELAY, &u) == 0) s->inflight--;
        else if (errno == ENODEV) s->inflight = 0;
        else usleep(2000);
    }
    pthread_mutex_lock(&s->lock);
    s->dead = 1;
    pthread_cond_signal(&s->cond);
    pthread_mutex_unlock(&s->lock);
    return NULL;
}

static void destroy(Stream *s) {
    if (s->running) {
        uint64_t one = 1;
        if (write(s->wake, &one, sizeof one) < 0) LOG("wake: %d", errno);
        pthread_join(s->thread, NULL);
    }
    // Requests the kernel would not give back keep their memory: it may still write to it.
    if (s->inflight == 0)
        for (int i = 0; i <= MAX_URBS; i++)
            if (s->urbs[i]) drop_urb(s, i);
    for (int i = 0; i < 3; i++) free(s->slot[i].data);
    if (s->wake >= 0) close(s->wake);
    pthread_mutex_destroy(&s->lock);
    pthread_cond_destroy(&s->cond);
    free(s);
}

static Stream *create(int fd, int endpoint, int iso, int packet, int payload_max, int exact, int capacity) {
    Stream *s = calloc(1, sizeof *s);
    if (!s) return NULL;
    s->fd = fd;
    s->endpoint = endpoint;
    s->iso = iso;
    s->packet = packet;
    s->payload_max = payload_max;
    s->exact = exact;
    s->capacity = capacity;
    s->fid = -1;
    s->broken_now = 1;      // we most likely join in the middle of a frame
    s->filling = 0;
    s->newest = 1;
    s->reading = 2;
    s->wake = eventfd(0, EFD_CLOEXEC);
    pthread_mutex_init(&s->lock, NULL);
    pthread_condattr_t a;
    pthread_condattr_init(&a);
    pthread_condattr_setclock(&a, CLOCK_MONOTONIC);
    pthread_cond_init(&s->cond, &a);
    pthread_condattr_destroy(&a);
    int ok = s->wake >= 0;
    for (int i = 0; i < 3; i++) ok = (s->slot[i].data = malloc(capacity)) && ok;
    if (ok) return s;
    destroy(s);
    return NULL;
}

// Waits for a frame newer than the last one. Returns its buffer, -1 for none in time, -2 for the end.
static int next_frame(Stream *s, int timeout_ms, int64_t out[8]) {
    int64_t end = now_ns() + timeout_ms * 1000000LL;
    struct timespec t = {end / 1000000000LL, end % 1000000000LL};
    pthread_mutex_lock(&s->lock);
    int64_t presses = s->presses;
    while (!s->fresh && !s->dead && s->presses == presses)
        if (pthread_cond_timedwait(&s->cond, &s->lock, &t) == ETIMEDOUT) break;
    int r = -1;
    if (s->fresh) {
        int i = s->reading;
        s->reading = s->newest;
        s->newest = i;
        s->fresh = 0;
        r = s->reading;
        out[0] = s->slot[r].len;
        out[1] = s->slot[r].time;
    } else if (s->dead) {
        r = -2;
    }
    out[2] = s->good;
    out[3] = s->broken;
    out[4] = s->skipped;
    out[5] = s->presses;
    out[6] = s->packet_errors;
    out[7] = __atomic_load_n(&s->transfers, __ATOMIC_RELAXED);
    pthread_mutex_unlock(&s->lock);
    return r;
}

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_com_trydent_scope_usb_UvcStream_##name

JNI(jlong, open)(JNIEnv *env, jclass c, jint fd, jint endpoint, jboolean iso, jint packet, jint payload_max,
                 jint exact, jint capacity, jint side_ep, jint side_size, jboolean vendor, jboolean small) {
    Stream *s = create(fd, endpoint, iso, packet, payload_max, exact, capacity);
    if (!s) return -ENOMEM;
    s->vendor = vendor;
    int e = submit_all(s, small ? 8 : ISO_PACKETS);
    if (e == 0) {
        if (side_ep) {
            // The button of a standard camera, or the channel of a supercamera that has to be kept empty.
            struct usbdevfs_urb *u = new_urb(vendor ? USBDEVFS_URB_TYPE_BULK : USBDEVFS_URB_TYPE_INTERRUPT, side_ep, side_size, 0);
            if (u) {
                int b = submit(s, u);
                s->urbs[MAX_URBS] = u;
                if (b) drop_urb(s, MAX_URBS);
                LOG("side endpoint %02x: %d", side_ep, b);
            }
        }
        e = -pthread_create(&s->thread, NULL, pump, s);
        s->running = e == 0;
    }
    if (e == 0) return (jlong) (intptr_t) s;
    for (int i = 0; i <= MAX_URBS; i++)
        if (s->urbs[i]) ioctl(fd, USBDEVFS_DISCARDURB, s->urbs[i]);
    struct usbdevfs_urb *u;
    for (int i = 0; i < 200 && s->inflight > 0; i++)
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &u) == 0) s->inflight--;
        else usleep(2000);
    destroy(s);
    return e;
}

JNI(jobject, buffer)(JNIEnv *env, jclass c, jlong h, jint i) {
    Stream *s = (Stream *) (intptr_t) h;
    return (*env)->NewDirectByteBuffer(env, s->slot[i].data, s->capacity);
}

JNI(jint, next)(JNIEnv *env, jclass c, jlong h, jint timeout_ms, jlongArray out) {
    int64_t v[8] = {0};
    int r = next_frame((Stream *) (intptr_t) h, timeout_ms, v);
    (*env)->SetLongArrayRegion(env, out, 0, 8, (const jlong *) v);
    return r;
}

JNI(jint, clearHalt)(JNIEnv *env, jclass c, jint fd, jint endpoint) {
    unsigned int ep = endpoint;
    return ioctl(fd, USBDEVFS_CLEAR_HALT, &ep) < 0 ? -errno : 0;
}

JNI(void, close)(JNIEnv *env, jclass c, jlong h) {
    destroy((Stream *) (intptr_t) h);
}
