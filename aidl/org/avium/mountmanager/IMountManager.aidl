// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.net.Uri;
import org.avium.mountmanager.AppEntry;
import org.avium.mountmanager.AssetInfo;
import org.avium.mountmanager.AvbInfoEntry;
import org.avium.mountmanager.BlockDeviceEntry;
import org.avium.mountmanager.DmDeviceEntry;
import org.avium.mountmanager.DsuPartitionEntry;
import org.avium.mountmanager.DsuSlotEntry;
import org.avium.mountmanager.ManagedResourceEntry;
import org.avium.mountmanager.MountLogEntry;
import org.avium.mountmanager.MountRule;
import org.avium.mountmanager.ServiceState;

interface IMountManager {
    ServiceState getState();
    AppEntry[] listApps(boolean runningOnly, String afterPackage, int maxCount);
    MountRule[] listRules();
    String getMountView(String packageName, int pid);
    String importAsset(in Uri uri, boolean image);
    String getAssetStatus(String assetId);
    void saveRule(in MountRule rule);
    void deleteRule(String ruleId);
    void applyNow();

    void setRuleEnabled(String ruleId, boolean enabled);
    void forceStopPackage(String packageName, int userId);
    AssetInfo[] listAssets();
    void deleteAsset(String assetId);
    String[] listDirectory(String path);
    MountLogEntry[] getLogs(int maxCount);
    void clearLogs();

    BlockDeviceEntry[] listBlockDevices();
    DmDeviceEntry[] listDmDevices();
    ManagedResourceEntry[] listManagedResources();
    AvbInfoEntry inspectAvbHashtree(String deviceOrId);
    String attachLoop(String name, String imageName, long offsetBytes, long sizeLimitBytes, boolean readOnly);
    void detachLoop(String id);
    String createLinear(String name, String device, long offsetSectors, long sectors, boolean readOnly);
    String createVerityFromAvb(String name, String deviceOrId, String verityMode);
    String createVerityManual(String name, String dataDevice, String hashDevice, int dataBlockSize, int hashBlockSize, long dataBlocks, long hashStartBlock, String algorithm, String rootDigest, String salt);
    String createCrypt(String name, String device, String cipher, in byte[] key, long sectors, long offsetSectors, long ivOffsetSectors, boolean readOnly);
    void removeMapping(String id);
    void setMappingSuspended(String id, boolean suspended);
    void forgetMissingResource(String id);
    String mountManagedDevice(String id, String fsType, boolean readOnly);
    void unmountManagedDevice(String id);

    DsuSlotEntry[] listDsuSlots();
    DsuPartitionEntry mapDsuPartition(String slot, String partitionName, boolean enableVerity, boolean readOnly);
    void unmapDsuPartition(String slot, String partitionName);
    String mountDsuPartition(String slot, String partitionName, String fsType, boolean readOnly);
    void unmountDsuPartition(String slot, String partitionName);
    String mountDsuUserdataAsExternal(String slot, int userId, String secret, boolean readOnly);
    void unmountDsuUserdataExternal(String slot);

    void formatManagedDevice(String id, String fsType);
    int checkManagedDevice(String id, String fsType);
}
