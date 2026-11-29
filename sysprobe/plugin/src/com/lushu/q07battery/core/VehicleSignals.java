package com.lushu.q07battery.core;

/** 编译期桩：构造签名必须与壳里的 Kotlin data class 完全一致。 */
public class VehicleSignals {
    public final float batteryPowerKw;
    public final float socPercent;
    public final float rangeKm;
    public final float fuelPercent;
    public final float speedKph;
    public final Gear gear;
    public final int engineRpm;
    public final boolean engineRunning;
    public final TurnSignal turnSignal;
    public final long timestampMs;
    public final String rawDebug;

    public VehicleSignals(float batteryPowerKw, float socPercent, float rangeKm, float fuelPercent,
                          float speedKph, Gear gear, int engineRpm, boolean engineRunning,
                          TurnSignal turnSignal, long timestampMs, String rawDebug) {
        this.batteryPowerKw = batteryPowerKw;
        this.socPercent = socPercent;
        this.rangeKm = rangeKm;
        this.fuelPercent = fuelPercent;
        this.speedKph = speedKph;
        this.gear = gear;
        this.engineRpm = engineRpm;
        this.engineRunning = engineRunning;
        this.turnSignal = turnSignal;
        this.timestampMs = timestampMs;
        this.rawDebug = rawDebug;
    }
}
