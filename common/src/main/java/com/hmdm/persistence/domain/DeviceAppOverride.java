package com.hmdm.persistence.domain;

import java.io.Serializable;

/** Per-device application policy override. */
public class DeviceAppOverride implements Serializable {
    private Integer deviceId;
    private int serialNumber;
    private String packageName;
    private String mode;
    private Integer applicationId;
    private Integer versionId;
    private int versionCode;
    private String payload;
    public Integer getDeviceId() { return deviceId; }
    public void setDeviceId(Integer deviceId) { this.deviceId = deviceId; }

    public int getSerialNumber() { return serialNumber; }
    public void setSerialNumber(int serialNumber) { this.serialNumber = serialNumber; }

    public String getPackageName() { return packageName; }
    public void setPackageName(String packageName) { this.packageName = packageName; }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }

    public Integer getApplicationId() { return applicationId; }
    public void setApplicationId(Integer applicationId) { this.applicationId = applicationId; }

    public Integer getVersionId() { return versionId; }
    public void setVersionId(Integer versionId) { this.versionId = versionId; }

    public int getVersionCode() { return versionCode; }
    public void setVersionCode(int versionCode) { this.versionCode = versionCode; }

    public String getPayload() { return payload; }
    public void setPayload(String payload) { this.payload = payload; }

}
