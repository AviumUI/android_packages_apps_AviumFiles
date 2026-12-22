// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable ServiceState {
    boolean mountnsAvailable;
    boolean blockdAvailable;
    boolean dsuAvailable;
    boolean ready;
    String message;
    long lastScanMillis;
    int activeRuleCount;
    int appliedProcessCount;
}
