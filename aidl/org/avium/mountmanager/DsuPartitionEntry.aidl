// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable DsuPartitionEntry {
    String slot;
    String name;
    boolean mapped;
    String blockDevice;
    String verityDevice;
    String mountPath;
    String fsType;
    long sizeBytes;
    boolean readOnly;
    boolean hasAvbHashtree;
    boolean inUseByRunningDsu;
}
