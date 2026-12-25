import android.os.SystemClock;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** Two-finger test gesture: Fingers DISPLAY X Y RADIUS0 RADIUS1 ANGLE0 ANGLE1 MS (fingers opposite each other around X,Y). */
public class Fingers {
    public static void main(String[] a) throws Exception {
        int display = Integer.parseInt(a[0]);
        float[] v = new float[7];
        for (int i = 0; i < 7; i++) v[i] = Float.parseFloat(a[i + 1]);
        Class<?> c = Class.forName("android.hardware.input.InputManagerGlobal");
        Object im = c.getMethod("getInstance").invoke(null);
        Method inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
        Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
        long down = SystemClock.uptimeMillis();
        int steps = Math.max(2, (int) (v[6] / 8));
        for (int i = -2; i <= steps + 2; i++) {
            float t = Math.max(0, Math.min(1, i / (float) steps));
            double angle = Math.toRadians(v[4] + (v[5] - v[4]) * t);
            float r = v[2] + (v[3] - v[2]) * t;
            int n = i == -2 || i == steps + 2 ? 1 : 2;
            int action = i == -2 ? MotionEvent.ACTION_DOWN : i == -1 ? MotionEvent.ACTION_POINTER_DOWN | 1 << 8
                : i == steps + 1 ? MotionEvent.ACTION_POINTER_UP | 1 << 8 : i == steps + 2 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent.PointerProperties[] p = new MotionEvent.PointerProperties[n];
            MotionEvent.PointerCoords[] q = new MotionEvent.PointerCoords[n];
            for (int k = 0; k < n; k++) {
                p[k] = new MotionEvent.PointerProperties(); p[k].id = k; p[k].toolType = MotionEvent.TOOL_TYPE_FINGER;
                q[k] = new MotionEvent.PointerCoords(); q[k].pressure = 1; q[k].size = 1;
                q[k].x = v[0] + (float) ((k == 0 ? 1 : -1) * r * Math.cos(angle)); q[k].y = v[1] + (float) ((k == 0 ? 1 : -1) * r * Math.sin(angle));
            }
            MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, n, p, q, 0, 0, 1, 1, 0, 0, 0x1002, 0);
            setDisplay.invoke(e, display);
            Object ok = inject.invoke(im, e, 2);
            if (!Boolean.TRUE.equals(ok)) System.err.println("event " + i + " was refused");
            e.recycle();
            Thread.sleep(8);
        }
    }
}
