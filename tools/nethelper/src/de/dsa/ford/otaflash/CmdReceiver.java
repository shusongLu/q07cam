package de.dsa.ford.otaflash;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import java.lang.reflect.Method;

/**
 * Tiny platform-signed helper (whitelisted package name de.dsa.ford.otaflash).
 * Only toggles /proc/sys/net/ipv4/conf/eth0/accept_local through netd.
 * Required so Q07HudBridge can relay to the real HUD while 172.16.119.2/32
 * is also assigned to tun0 to sink the native HUD stream.
 */
public class CmdReceiver extends BroadcastReceiver {
    private static final String TAG = "Q07NetHelper";

    @Override public void onReceive(Context ctx, Intent in) {
        try {
            if (in == null) return;
            if (!"sysctl".equals(in.getStringExtra("cmd"))) return;
            int family = in.getIntExtra("family", 0);
            int which = in.getIntExtra("which", -1);
            String ifname = in.getStringExtra("ifname");
            String param = in.getStringExtra("param");
            String value = in.getStringExtra("value");
            if (family != 4 || which != 1 || !"eth0".equals(ifname)
                    || !"accept_local".equals(param)
                    || (!"0".equals(value) && !"1".equals(value))) {
                Log.w(TAG, "rejected sysctl request");
                return;
            }
            IBinder netd = getNetd();
            if (netd == null) {
                Log.w(TAG, "netd not found");
                return;
            }
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken("android.net.INetd");
                d.writeInt(family);
                d.writeInt(which);
                d.writeString(ifname);
                d.writeString(param);
                d.writeString(value);
                boolean tr = netd.transact(18, d, r, 0);
                String ex = null;
                try { r.readException(); } catch (Throwable t) { ex = String.valueOf(t); }
                Log.i(TAG, "setProcSysNet accept_local=" + value + " tr=" + tr
                        + (ex == null ? "" : " ex=" + ex));
            } finally {
                d.recycle();
                r.recycle();
            }
        } catch (Throwable t) {
            Log.e(TAG, "cmd failed: " + t, t);
        }
    }

    private static IBinder getNetd() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method m = sm.getMethod("getService", String.class);
        return (IBinder) m.invoke(null, "netd");
    }
}
