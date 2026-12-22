// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

parcelable AvbInfoEntry {
    boolean hasAvbFooter;
    boolean hasHashtree;
    String devicePath;
    long imageSize;
    long treeOffset;
    long treeSize;
    int dataBlockSize;
    int hashBlockSize;
    String hashAlgorithm;
    String rootDigest;
    String salt;
    long fecOffset;
    long fecSize;
    int fecNumRoots;
    String message;
}
