// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable ManagedResourceEntry {
    String id;
    String kind;
    String path;
    String[] dependencies;
    long sizeBytes;
    boolean readOnly;
    String mountPath;
    String status;
}
