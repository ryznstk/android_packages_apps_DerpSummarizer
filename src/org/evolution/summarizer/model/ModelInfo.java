/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.model;

import org.json.JSONException;
import org.json.JSONObject;

/** One downloadable model from the catalog. */
public final class ModelInfo {
    public final String id;
    public final String name;
    public final String description;
    public final String version;
    public final String url;
    public final String sha256;
    public final long size;
    public final String license;
    /** Page the user must open and accept before this model can be downloaded. */
    public final String licenseUrl;

    ModelInfo(JSONObject json) throws JSONException {
        id = json.getString("id");
        name = json.getString("name");
        description = json.optString("description");
        version = json.getString("version");
        url = json.getString("url");
        sha256 = json.getString("sha256").toLowerCase();
        size = json.getLong("size");
        license = json.optString("license");
        licenseUrl = json.optString("licenseUrl");
    }

    /** True when the catalog requires an explicit accept before download. */
    public boolean requiresLicenseAcceptance() {
        return !licenseUrl.isEmpty();
    }
}
