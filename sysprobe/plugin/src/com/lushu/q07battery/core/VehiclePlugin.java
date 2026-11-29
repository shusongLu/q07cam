package com.lushu.q07battery.core;

public interface VehiclePlugin {
    int interfaceVersion();

    void start(PluginHost host);

    void stop();

    String version();
}
