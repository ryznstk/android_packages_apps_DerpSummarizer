/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.summarizer.model;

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

    ModelInfo(JSONObject json) throws JSONException {
        id = json.getString("id");
        name = json.getString("name");
        description = json.optString("description");
        version = json.getString("version");
        url = json.getString("url");
        sha256 = json.getString("sha256").toLowerCase();
        size = json.getLong("size");
        license = json.optString("license");
    }
}
