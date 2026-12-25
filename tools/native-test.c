// Host test of the packet -> frame code: cc -fsanitize=address,undefined, see tools/test-native.sh
#include "../app/src/main/c/uvcstream.c"
#include <assert.h>

static void pkt(Stream *s, int flags, const uint8_t *d, int n) {
    uint8_t b[4096] = {12, 0x80 | flags};
    memcpy(b + 12, d, n);
    iso_packet(s, b, n + 12);
}

static int take(Stream *s, int64_t *o) { return next_frame(s, 0, o); }

int main(void) {
    int64_t o[8];
    uint8_t raw[1000];
    for (int i = 0; i < 1000; i++) raw[i] = i;

    // Raw: joins mid-frame (dropped), then whole frames, one short frame, one with the error bit.
    Stream *s = create(-1, 0x81, 1, 3060, 3060, 1000, 1000);
    pkt(s, 0, raw, 300); pkt(s, 2, raw, 100);
    assert(take(s, o) == -1 && o[3] == 1);
    pkt(s, 1, raw, 600); pkt(s, 1 | 2, raw + 600, 400);
    int r = take(s, o);
    assert(r >= 0 && o[0] == 1000 && o[2] == 1 && !memcmp(s->slot[r].data, raw, 1000));
    pkt(s, 0, raw, 600); pkt(s, 1, raw, 600);              // no end flag, next frame starts
    assert(take(s, o) == -1 && o[3] == 2);
    pkt(s, 1 | 2, raw + 600, 400);
    assert(take(s, o) >= 0 && o[2] == 2);
    pkt(s, 0 | 0x40, raw, 600); pkt(s, 2, raw + 600, 400);
    assert(take(s, o) == -1 && o[3] == 3);
    pkt(s, 1, raw, 1000); pkt(s, 1 | 2, raw, 500);         // too much data
    assert(take(s, o) == -1 && o[3] == 4);
    for (int k = 0; k < 5; k++) { pkt(s, k & 1, raw, 1000); pkt(s, (k & 1) | 2, raw, 0); }
    r = take(s, o);
    assert(r >= 0 && o[4] == 4 && take(s, o) == -1);       // only the newest is handed out
    uint8_t junk[] = {0, 1, 200, 3};
    iso_packet(s, junk, 4); iso_packet(s, junk, 1); iso_packet(s, junk, 0);
    destroy(s);

    // MJPEG: size varies, padding is cut off, a file without its end is refused.
    s = create(-1, 0x81, 1, 3060, 3060, 0, 5000);
    uint8_t j[60] = {0xFF, 0xD8, 1, 2, 3, 0xFF, 0xD9};
    pkt(s, 1 | 2, j, 60);
    assert(take(s, o) == -1);
    pkt(s, 0 | 2, j, 60);
    assert(take(s, o) >= 0 && o[0] == 7);
    pkt(s, 1 | 2, j, 6);
    assert(take(s, o) == -1 && o[3] == 2);
    pkt(s, 0, j, 60); pkt(s, 1, j, 60);                    // camera that never sends the end flag
    assert(take(s, o) >= 0 && o[0] == 7);
    destroy(s);

    // Bulk: payloads that span requests, ended by a short request or by the negotiated size.
    s = create(-1, 0x82, 0, 512, 2048, 3000, 3000);
    uint8_t c[1024] = {2, 0}, d[3000];
    int eof = 0;
    s->broken_now = 0;
    for (int f = 0; f < 3; f++) {
        c[1] = f & 1; memset(c + 2, f + 1, 1022);
        memset(d, f + 1, sizeof d);
        bulk_chunk(s, c, 1024, 1024, &eof); bulk_chunk(s, d, 1024, 1024, &eof);   // 2046 bytes of picture
        c[1] |= 2;
        bulk_chunk(s, c, 956, 1024, &eof);                                        // 954 more, short
        r = take(s, o);
        assert(r >= 0 && o[0] == 3000 && !memcmp(s->slot[r].data, d, 3000));
    }
    destroy(s);
    // Supercamera: packets cut at any place, a foreign packet between, a damaged frame, the button.
    for (int cut = 1; cut < 60; cut++) {
        s = create(-1, 0x81, 0, 512, 0, 0, 5000);
        s->vendor = 1;
        uint8_t w[4000], jpg[1500];
        int n = 0, frames = 0;
        memset(jpg, 0x55, sizeof jpg);
        jpg[0] = 0xFF; jpg[1] = 0xD8; jpg[1498] = 0xFF; jpg[1499] = 0xD9;
        for (int f = 0; f < 3; f++) {
            for (int at = 0; at < 1500; at += 700) {
                int k = 1500 - at < 700 ? 1500 - at : 700;
                uint8_t h[12] = {0xAA, 0xBB, 7, (k + 7) & 255, (k + 7) >> 8, f, 0, f == 1 && at == 700 ? 2 : 0};
                if (f == 1 && at == 700) h[4] = 200;                     // nonsense length: this frame is lost
                memcpy(w + n, h, 12); memcpy(w + n + 12, jpg + at, k); n += 12 + k;
                if (n > 2500) { for (int i = 0; i < n; i += cut) vendor_bytes(s, w + i, n - i < cut ? n - i : cut); n = 0; }
            }
            uint8_t reply[] = {0xAA, 0xBB, 0x0B, 1, 0, 0};
            memcpy(w + n, reply, 6); n += 6;
        }
        for (int i = 0; i < n; i += cut) vendor_bytes(s, w + i, n - i < cut ? n - i : cut);
        r = take(s, o);
        frames = o[2];
        assert(r >= 0 && o[0] == 1500 && !memcmp(s->slot[r].data, jpg, 1500) && frames == 2 && o[3] >= 1);
        uint8_t b[] = {0xAA, 0xBB, 7, 20, 0, 9, 0, 2, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
        vendor_bytes(s, b, sizeof b); vendor_bytes(s, b, sizeof b);
        assert(s->presses == 1);
        for (int i = 0; i < 20000; i++) { uint8_t x[7]; for (int k = 0; k < 7; k++) x[k] = "\xAA\xBB\x07\xFF\xD9\x00\x20"[rand() % 7]; vendor_bytes(s, x, 7); }
        destroy(s);
    }
    puts("native: ok");
}
