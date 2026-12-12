package com.mvuzo.work;

// Maths for GPS positions: how far apart two points on Earth are
public final class Geo {
    // The average radius of the Earth, in metres
    private static final double EARTH_RADIUS_M = 6_371_008.8;

    // Nobody needs to create a Geo object; we only use its static method
    private Geo() {}

    /** Great-circle distance in metres (haversine). */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        // How far apart the two points are north-south and east-west, in radians
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        // The haversine formula: works out the distance along the curve of the Earth
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        // Turn the result into metres (Math.min guards against tiny rounding errors above 1)
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
