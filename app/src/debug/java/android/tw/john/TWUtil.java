package android.tw.john;

import android.os.Handler;
import android.util.Log;

/**
 * Emulator stand-in for Topway's framework class, in debug builds only. On the unit the framework's own class is found
 * first, so this one never runs there. Messages are sent in with FakeTwReceiver; writes go to logcat under "FakeTW".
 */
public class TWUtil {
    private static Handler handler;

    public TWUtil() {
    }

    public int open(short[] ids) {
        Log.i("FakeTW", "open " + ids.length + " ids");
        return 0;
    }

    public void start() {
    }

    public void addHandler(String tag, Handler h) {
        Log.i("FakeTW", "addHandler " + tag);
        handler = h;
    }

    public int write(int id, int a) {
        Log.i("FakeTW", String.format("write 0x%04x %d", id, a));
        return 0;
    }

    public static void send(int what, int arg1, int arg2, Object obj) {
        Handler h = handler;
        if (h != null) h.obtainMessage(what, arg1, arg2, obj).sendToTarget();
    }
}
