package com.lushu.q07battery.core;

import android.content.Context;

public interface PluginHost {
    void emit(VehicleSignals signals);

    Context getAppContext();

    void log(String msg);

    void status(String msg);
}
