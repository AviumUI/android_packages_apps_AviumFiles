// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable DmDeviceEntry {
    String name;
    String devPath;
    String uuid;
    long sizeBytes;
    boolean readOnly;
    boolean suspended;
    boolean managed;
    String verityState;
    String[] targetSummaries;
}
