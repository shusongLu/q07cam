package com.lushu.q07shell.api;

import android.content.Context;
import android.view.ViewGroup;

public interface Plugin {
    int apiVersion();

    String version();

    void onCreate(Context ctx, Host host, ViewGroup container);

    void onResume();

    void onPause();

    void onDestroy();
}
