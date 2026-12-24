package com.mystipixel.royalbazaar.market;

/** One {@code rb_state} row as read from the database. */
public record StateRow(String id, double mid, double midYesterday, boolean frozen, long version, long updatedAt) {

    /** This row as seen by an item that shares its price at {@code ratio} times. */
    StateRow times(String other, double ratio) {
        return new StateRow(other, mid * ratio, midYesterday * ratio, frozen, version, updatedAt);
    }
}
