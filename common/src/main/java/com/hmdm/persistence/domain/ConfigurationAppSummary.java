/*
 * Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0.
 */
package com.hmdm.persistence.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/** App facts on one configuration card. A library lookup alone cannot establish the version in use. */
@Data
public class ConfigurationAppSummary {
    private int configurationId;
    private long assignedCount;
    private Integer mainAppId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String mainAppName;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String mainAppPkg;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String mainAppVersion;
}
