import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import java.util.*;

/**
 * Multi-finger touch injection without root, for devices that cannot run tools/touch-inject.
 * Run as the shell user by tools/test-pc-keyboard.sh (`app_process`); the fingers all land in one Android window.
 * Arguments, six numbers per finger: X Y DOWN_MS UP_MS X2 Y2 (X2 or Y2 negative: the finger stays where it landed).
 */
public class Inject {
    static Object im; static Method inj;
    static long downTime;
    static void send(int action, List<Integer> act, double[][] pos) throws Exception {
        int n = act.size();
        MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[n];
        for (int i = 0; i < n; i++) {
            pp[i] = new MotionEvent.PointerProperties(); pp[i].id = act.get(i); pp[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            pc[i] = new MotionEvent.PointerCoords(); pc[i].x = (float) pos[act.get(i)][0]; pc[i].y = (float) pos[act.get(i)][1]; pc[i].pressure = 1; pc[i].size = 1;
        }
        MotionEvent e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, n, pp, pc, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        inj.invoke(im, e, 0);
        e.recycle();
    }
    public static void main(String[] a) throws Exception {
        Class<?> c = Class.forName("android.hardware.input.InputManager");
        im = c.getMethod("getInstance").invoke(null);
        inj = c.getMethod("injectInputEvent", InputEvent.class, int.class);
        int nf = a.length / 6;
        double[][] f = new double[nf][6];
        for (int i = 0; i < nf; i++) for (int j = 0; j < 6; j++) f[i][j] = Double.parseDouble(a[i * 6 + j]);
        double end = 0; for (double[] x : f) end = Math.max(end, x[3]);
        boolean[] down = new boolean[nf];
        double[][] pos = new double[nf][2];
        long t0 = SystemClock.uptimeMillis() + 30;
        boolean any = false;
        for (double t = 0; t <= end + 8; t += 8) {
            long target = t0 + (long) t; long now = SystemClock.uptimeMillis(); if (target > now) Thread.sleep(target - now);
            for (int i = 0; i < nf; i++) {
                double k = f[i][3] > f[i][2] ? Math.min(1, Math.max(0, (t - f[i][2]) / (f[i][3] - f[i][2]))) : 1;
                double x2 = f[i][4] < 0 ? f[i][0] : f[i][4], y2 = f[i][5] < 0 ? f[i][1] : f[i][5];
                pos[i][0] = f[i][0] + (x2 - f[i][0]) * k; pos[i][1] = f[i][1] + (y2 - f[i][1]) * k;
            }
            boolean moved = false;
            for (int i = 0; i < nf; i++) {
                List<Integer> act = new ArrayList<>(); for (int j = 0; j < nf; j++) if (down[j]) act.add(j);
                if (!down[i] && t >= f[i][2] && t < f[i][3]) {
                    down[i] = true; act.add(i); Collections.sort(act);
                    if (!any) { any = true; downTime = SystemClock.uptimeMillis(); send(MotionEvent.ACTION_DOWN, act, pos); }
                    else send(MotionEvent.ACTION_POINTER_DOWN | (act.indexOf(i) << MotionEvent.ACTION_POINTER_INDEX_SHIFT), act, pos);
                } else if (down[i] && t >= f[i][3]) {
                    if (act.size() == 1) { send(MotionEvent.ACTION_UP, act, pos); any = false; }
                    else send(MotionEvent.ACTION_POINTER_UP | (act.indexOf(i) << MotionEvent.ACTION_POINTER_INDEX_SHIFT), act, pos);
                    down[i] = false;
                } else if (down[i]) moved = true;
            }
            if (moved) { List<Integer> act = new ArrayList<>(); for (int j = 0; j < nf; j++) if (down[j]) act.add(j); send(MotionEvent.ACTION_MOVE, act, pos); }
        }
    }
}
