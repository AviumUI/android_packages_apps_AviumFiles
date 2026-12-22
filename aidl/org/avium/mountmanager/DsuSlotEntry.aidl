// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import org.avium.mountmanager.DsuPartitionEntry;

parcelable DsuSlotEntry {
    String slot;
    boolean active;
    boolean running;
    boolean enabled;
    DsuPartitionEntry[] partitions;
    boolean userdataExternalMounted;
    String userdataExternalVolId;
    String userdataExternalUuid;
    String userdataExternalPath;
}
