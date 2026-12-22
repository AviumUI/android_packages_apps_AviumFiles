// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable AppEntry {
    String packageName;
    String label;
    int uid;
    int userId;
    boolean isSystem;
    int[] pids;
    int ruleCount;
}
