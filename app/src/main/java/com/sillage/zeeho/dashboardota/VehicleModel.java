package com.sillage.zeeho.dashboardota;

import java.io.IOException;

/** UI selection is a routing constraint, never evidence of a connected instrument's model. */
enum VehicleModel {
    NONE("请选择车型"),
    AE5I("AE5i / AE5i Pro"),
    AE4_MAX_MY25("AE4 Max MY25"),
    AE7_FB70("AE7 / FB70");

    final String label;
    VehicleModel(String label) { this.label = label; }
    static VehicleModel from(String name) {
        if (AE5I.name().equals(name)) return AE5I;
        if (AE4_MAX_MY25.name().equals(name)) return AE4_MAX_MY25;
        if (AE7_FB70.name().equals(name)) return AE7_FB70;
        return NONE;
    }
    void requireSelected() throws IOException {
        if (this == NONE) throw new IOException("请先选择车型");
    }
    void requireMatch(PackageVerifier.Profile profile) throws IOException {
        requireSelected();
        boolean matched = switch (this) {
            case AE5I -> profile == PackageVerifier.Profile.EXISTING_AE5I;
            case AE4_MAX_MY25 -> profile == PackageVerifier.Profile.AE4_MAX_MY25_FE41;
            case AE7_FB70 -> profile == PackageVerifier.Profile.AE7_FB70;
            default -> false;
        };
        if (!matched) throw new IOException("固件与所选车型不匹配，未发送");
    }
}
