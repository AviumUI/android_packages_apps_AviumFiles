// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable MountLogEntry {
    long timestampMillis;
    String level;
    String tag;
    String message;
}
