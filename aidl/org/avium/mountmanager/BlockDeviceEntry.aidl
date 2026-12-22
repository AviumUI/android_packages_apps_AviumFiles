// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable BlockDeviceEntry {
    String name;
    String devPath;
    String kind;
    String dmName;
    String dmUuid;
    String byNameAlias;
    String backingFile;
    String fsType;
    long sizeBytes;
    boolean readOnly;
    boolean isManaged;
    boolean isDsu;
    String[] slaves;
    String[] holders;
}
