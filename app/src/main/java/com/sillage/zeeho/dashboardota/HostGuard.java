package com.sillage.zeeho.dashboardota;

public final class HostGuard {

    public static final String DEFAULT_HOST = "192.168.0.1";

    private static final String[] CAR_HOSTS = {"192.168.0.1", "192.168.49.1"};

    private HostGuard() {
    }

    /** True iff the given host is one of the car's candidate hosts. */
    public static boolean isCarHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim();
        for (String candidate : CAR_HOSTS) {
            if (candidate.equals(h)) {
                return true;
            }
        }
        return false;
    }

}
