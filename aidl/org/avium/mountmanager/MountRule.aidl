// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable MountRule {
    String id;
    String packageName;
    int userId;
    // Supported modes: "hide", "hide_contents", "magic", "bind_file", "block", "dsu".
    String mode;
    String assetId;
    String target;
    String relativePath;
    String filesystem;
    String extra;
    boolean enabled;
    String status;
    int appliedPidCount;
}
