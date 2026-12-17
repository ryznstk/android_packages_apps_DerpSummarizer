/*
 * SPDX-FileCopyrightText: oddlyspaced
 * SPDX-License-Identifier: Apache-2.0
 */

package org.evolution.summarizer.model;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The list of models that can be downloaded, as published in models.json. */
public final class ModelCatalog {
    public static final int SCHEMA = 1;

    public final String defaultId;
    public final List<ModelInfo> models;

    private ModelCatalog(String defaultId, List<ModelInfo> models) {
        this.defaultId = defaultId;
        this.models = Collections.unmodifiableList(models);
    }

    /** Parses a catalog. Throws if it is malformed or uses a newer schema. */
    public static ModelCatalog parse(String text) throws JSONException {
        JSONObject root = new JSONObject(text);
        if (root.getInt("schema") > SCHEMA) {
            throw new JSONException("unsupported catalog schema " + root.getInt("schema"));
        }
        JSONArray array = root.getJSONArray("models");
        List<ModelInfo> models = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            models.add(new ModelInfo(array.getJSONObject(i)));
        }
        if (models.isEmpty()) throw new JSONException("catalog has no models");
        String defaultId = root.optString("default", models.get(0).id);
        return new ModelCatalog(defaultId, models);
    }

    @Nullable
    public ModelInfo find(@Nullable String id) {
        for (ModelInfo model : models) {
            if (model.id.equals(id)) return model;
        }
        return null;
    }

    public ModelInfo defaultModel() {
        ModelInfo model = find(defaultId);
        return model != null ? model : models.get(0);
    }
}
