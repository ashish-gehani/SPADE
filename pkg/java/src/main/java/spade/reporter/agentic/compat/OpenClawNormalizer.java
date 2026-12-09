/*
 --------------------------------------------------------------------------------
 SPADE - Support for Provenance Auditing in Distributed Environments.
 Copyright (C) 2026 SRI International

 This program is free software: you can redistribute it and/or modify it under
 the terms of the GNU General Public License as published by the Free Software
 Foundation, either version 3 of the License, or (at your option) any later
 version.
 --------------------------------------------------------------------------------
 */
package spade.reporter.agentic.compat;

import java.util.Iterator;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.OtlpSpan;

/**
 * Interprets OpenClaw gateway spans for the shared semantic view.
 *
 * <p>Supplies missing workflow operations for known run spans, clears the
 * operation used for mapping model-usage accounting spans, extracts content
 * from supported tool-result objects, and maps OpenClaw error fields.
 * These changes affect the semantic interpretation; the original span and
 * its reported attribute values remain unchanged.
 */
final class OpenClawNormalizer implements Normalizer {

    @Override
    public String name() {
        return "openclaw";
    }

    @Override
    public boolean supports(OtlpSpan span) {
        // Recognize OpenClaw attributes, its instrumentation scope, or a
        // span name with the OpenClaw prefix.
        for (String key : span.typedAttributes.keySet()) {
            if (key.startsWith("openclaw.")) {
                return true;
            }
        }
        return "openclaw".equals(span.scopeName) || span.name.startsWith("openclaw.");
    }

    @Override
    public void normalize(OtlpSpan span, SemanticView.Builder values) {
        // Model-usage spans report accounting information. Clear their effective
        // operation so a reported chat value does not classify them as model
        // invocations. Keep the original operation as reported evidence.
        if ("openclaw.model.usage".equals(span.name)) {
            values.overrideInterpretation(Conventions.OPERATION_NAME, null,
                    "span.name=openclaw.model.usage");
        } else if (Content.absent(values.get(Conventions.OPERATION_NAME))
                && ("openclaw.run".equals(span.name)
                        || "openclaw.harness.run".equals(span.name))) {
            // Known run spans supply a workflow operation only when it is missing.
            values.fill(Conventions.OPERATION_NAME, "invoke_workflow", "span.name");
        }

        // Extract a single text block from a supported tool-result object so it
        // can match the content carried in model messages. JSON-encoded text is
        // decoded when possible. Keep the original result as reported evidence.
        Object text = envelopeText(values.get(Conventions.TOOL_CALL_RESULT));
        if (text != null) {
            values.overrideInterpretation(Conventions.TOOL_CALL_RESULT, text,
                    Conventions.TOOL_CALL_RESULT);
        }

        // Vendor error fields fill missing error annotations; placeholder
        // values are ignored.
        Object category = values.get("openclaw.errorCategory");
        if (!Normalizer.placeholder(category)) {
            Normalizer.fill(values, "error.type", category,
                    "openclaw.errorCategory");
        }
        Object message = values.get("openclaw.error");
        if (!Normalizer.placeholder(message)) {
            Normalizer.fill(values, "error.message", message,
                    "openclaw.error");
        }
    }

    /**
     * Extracts content from an object containing one text block and optional
     * details. Returns null if other top-level fields are present or the content
     * is not a single text block with a string-valued text field.
     *
     * <p>The extracted string is decoded as JSON when possible, so the returned
     * value may be structured content rather than a string.
     */
    private static Object envelopeText(Object value) {
        if (Normalizer.placeholder(value)) {
            return null;
        }
        Object structured = Content.structured(value);
        if (!(structured instanceof JSONObject)) {
            return null;
        }
        JSONObject object = (JSONObject) structured;
        // Limit unwrapping to the known result envelope; additional top-level
        // fields may carry information that extracting the text would discard.
        for (Iterator<?> keys = object.keys(); keys.hasNext();) {
            Object key = keys.next();
            if (!"content".equals(key) && !"details".equals(key)) {
                return null;
            }
        }
        JSONArray content = object.optJSONArray("content");
        if (content == null || content.length() != 1) {
            return null;
        }
        JSONObject block = content.optJSONObject(0);
        if (block == null || !"text".equals(block.optString("type"))
                || !(block.opt("text") instanceof String)) {
            return null;
        }
        return Content.structured(block.opt("text"));
    }
}
