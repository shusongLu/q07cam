package com.lushu.plugin;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;

/** One-time VPN consent prompt for HudProxyVpnService. */
public class HudVpnConsentActivity extends Activity {
    private int pendingMode = HudProxyVpnService.MODE_COMPOSITE;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            Intent cur = getIntent();
            if (cur != null) pendingMode = cur.getIntExtra("mode", HudProxyVpnService.MODE_COMPOSITE);
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                startActivityForResult(prep, 1);
            } else {
                startBridge();
                finish();
            }
        } catch (Throwable t) {
            finish();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (res == RESULT_OK) startBridge();
        finish();
    }

    private void startBridge() {
        try {
            HudProxyVpnService.start(this, pendingMode);
        } catch (Throwable ignored) {
        }
    }
}
