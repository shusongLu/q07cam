package com.lushu.plugin;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 通过 NaviService 公开的 INaviBinder -> IMapBinder 控制导航服务的截图循环。
 * HUD 地图（mapId=2）的截图循环是导航服务往 ws://172.16.119.2:10002 推流的源头，
 * 调用 stopScreenshot(2) 可以暂停系统那条 SR/地图推流，而不杀导航服务。
 */
final class NaviHudControl {
    private static final String TAG = "Q07NaviHud";
    private static final String NAVI_ACTION = "com.incall.apps.navi.service.NaviService";
    private static final String NAVI_PKG = "com.incall.apps.navi.service";
    private static final String D_INAVI = "com.incall.apps.navi.service.common.aidl.INaviBinder";
    private static final String D_IMAP = "com.incall.apps.navi.service.common.aidl.map.IMapBinder";

    static boolean stopHudScreenshot(Context ctx, int mapId) {
        return callMapBinder(ctx, 62, mapId);
    }

    static boolean callMapBinder(Context ctx, int txCode, int mapId) {
        final CountDownLatch latch = new CountDownLatch(1);
        final IBinder[] holder = new IBinder[1];
        ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                holder[0] = binder;
                latch.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                holder[0] = null;
            }
        };
        boolean bound = false;
        try {
            Intent it = new Intent(NAVI_ACTION);
            it.setPackage(NAVI_PKG);
            bound = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "bind: " + t);
        }
        IBinder navi = null;
        if (bound) {
            try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            navi = holder[0];
        }
        boolean ok = false;
        try {
            if (navi != null) {
                Parcel d = Parcel.obtain(), r = Parcel.obtain();
                try {
                    d.writeInterfaceToken(D_INAVI);
                    if (!navi.transact(1, d, r, 0)) { // getMapBinder()
                        Log.w(TAG, "getMapBinder transact failed");
                        return false;
                    }
                    String e1 = null;
                    try { r.readException(); } catch (Throwable ex) { e1 = String.valueOf(ex); }
                    IBinder mapBinder = r.readStrongBinder();
                    if (e1 != null) Log.w(TAG, "getMapBinder exception: " + e1);
                    if (mapBinder == null) {
                        Log.w(TAG, "mapBinder null");
                        return false;
                    }
                    Parcel d2 = Parcel.obtain(), r2 = Parcel.obtain();
                    try {
                        d2.writeInterfaceToken(D_IMAP);
                        d2.writeInt(mapId);
                        boolean tr = mapBinder.transact(txCode, d2, r2, 0);
                        String err = null;
                        try { r2.readException(); } catch (Throwable ex) { err = String.valueOf(ex); }
                        String val = "";
                        try {
                            if (r2.dataAvail() >= 4) val = " ret=" + r2.readInt();
                        } catch (Throwable ignored) {}
                        ok = tr && err == null;
                        Log.i(TAG, "mapBinder transact code=" + txCode + " mapId=" + mapId
                                + " -> " + tr + val + (err == null ? "" : " EX=" + err));
                    } finally {
                        d2.recycle();
                        r2.recycle();
                    }
                } finally {
                    d.recycle();
                    r.recycle();
                }
            } else {
                Log.w(TAG, "navi binder null bound=" + bound);
            }
        } catch (Throwable t) {
            Log.w(TAG, "call: " + t);
        } finally {
            if (bound) {
                try { ctx.unbindService(conn); } catch (Throwable ignored) {}
            }
        }
        return ok;
    }
}
