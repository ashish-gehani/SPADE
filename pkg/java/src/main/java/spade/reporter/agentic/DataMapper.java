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
package spade.reporter.agentic;

import java.util.LinkedHashMap;
import java.util.Map;

import spade.reporter.agentic.semconv.Content;
import spade.reporter.agentic.semconv.Conventions;
import spade.reporter.agentic.semconv.SemanticView;
import spade.reporter.otlp.Values;
import spade.vertex.prov.Entity;

/**
 * Maps retrieval results, memory records, and prompt-template variables to
 * provenance Entities and edges.
 */
final class DataMapper {

    private final ProvWriter writer;
    private final AnnotationPolicy annotations;

    DataMapper(ProvWriter writer, AnnotationPolicy annotations) {
        this.writer = writer;
        this.annotations = annotations;
    }

    /** Records captured prompt-template variable values as inputs to the Activity. */
    void promptVariables(MappingContext mapping) {
        for (Map.Entry<String, Object> entry : mapping.semantic.values.entrySet()) {
            String key = entry.getKey();
            // Select named prompt variables that carry a value.
            if (!key.startsWith(Conventions.PROMPT_VARIABLE_PREFIX)
                    || Content.absent(entry.getValue())) {
                continue;
            }
            // Keep the variable name and telemetry source in usage-edge context.
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, mapping.semantic.source(key));
            context.put("prompt.variable.name",
                    key.substring(Conventions.PROMPT_VARIABLE_PREFIX.length()));
            writer.emitUsed(mapping.activity,
                    writer.emitEntity(mapping.span,
                            Values.valueToString(entry.getValue())),
                    mapping.span, "prompt_variable", context);
        }
    }

    /**
     * Records the retrieval query as input and the returned list as generated
     * output. Derives the result list from the existing documents it contains.
     */
    void retrieval(MappingContext mapping) {
        SemanticView observation = mapping.semantic;
        // Record query text as input to the retrieval Activity.
        String queryKey = Conventions.RETRIEVAL_QUERY_TEXT;
        if (observation.has(queryKey)) {
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(queryKey));
            writer.emitUsed(mapping.activity,
                    writer.emitEntity(mapping.span, observation.string(queryKey)),
                    mapping.span, "retrieval_query", context);
        }
        String documentsKey = Conventions.RETRIEVAL_DOCUMENTS;
        if (!observation.has(documentsKey)) {
            return;
        }
        Content.ObjectList list =
                Content.ObjectList.of(observation.get(documentsKey));
        if (list.malformed) {
            // Preserve a malformed result list as unparsed output.
            writer.emitUnparsed(mapping.activity, mapping.span, list.raw,
                    "retrieval_result", observation.source(documentsKey), true);
            return;
        }
        // The retrieval generates the result list, not the selected documents.
        Entity selection = writer.emitEntity(mapping.span,
                Values.canonical(list.raw), "retrieval_result", null);
        Map<String, String> context = new LinkedHashMap<>();
        context.put(GraphAttributes.SOURCE, observation.source(documentsKey));
        context.put("document.count", String.valueOf(list.items.size()));
        annotations.semantic(context, observation, "gen_ai.data_source.id",
                GraphAttributes.DATA_SOURCE_ID);
        annotations.semantic(context, observation, "gen_ai.retrieval.top_k",
                GraphAttributes.RETRIEVAL_TOP_K);
        writer.emitWasGeneratedBy(selection, mapping.activity, mapping.span,
                "retrieval_result", context);

        // Exclude score and rank from document identity; attach result positions
        // and reported scores to derivation edges.
        for (int i = 0; i < list.items.size(); i++) {
            Object document = list.items.get(i);
            Entity entity = writer.emitEntity(mapping.span,
                    Values.valueToString(
                            Content.withoutQuerySpecificFields(document)));
            Map<String, String> derivation = new LinkedHashMap<>();
            derivation.put(GraphAttributes.ROLE, "retrieval_document");
            derivation.put("document.index", String.valueOf(i));
            AnnotationPolicy.put(derivation, "document.id",
                    Content.identifierOf(document));
            AnnotationPolicy.put(derivation, "document.score",
                    Content.scoreOf(document));
            writer.emitWasDerivedFrom(selection, entity, derivation);
        }
    }

    /**
     * Maps memory searches to queries and result lists. Creation, update, and
     * upsert operations use the supplied records as inputs.
     */
    void memory(MappingContext mapping) {
        String operation = mapping.operation;
        if (operation == null) {
            return;
        }
        SemanticView observation = mapping.semantic;
        String recordsKey = Conventions.MEMORY_RECORDS;
        // A search uses a query and returns a selection of existing records.
        if ("search_memory".equals(operation)) {
            String queryKey = Conventions.MEMORY_QUERY_TEXT;
            if (observation.has(queryKey)) {
                Map<String, String> context = new LinkedHashMap<>();
                context.put(GraphAttributes.SOURCE, observation.source(queryKey));
                writer.emitUsed(mapping.activity,
                        writer.emitEntity(mapping.span, observation.string(queryKey)),
                        mapping.span, "memory_query", context);
            }
            if (!observation.has(recordsKey)) {
                return;
            }
            Content.ObjectList list =
                    Content.ObjectList.of(observation.get(recordsKey));
            if (list.malformed) {
                // Preserve a malformed record list as unparsed search output.
                writer.emitUnparsed(mapping.activity, mapping.span, list.raw,
                        "memory_search_result", observation.source(recordsKey), true);
                return;
            }
            // Generate the result-list Entity, then derive it from its records.
            Entity selection = writer.emitEntity(mapping.span,
                    Values.canonical(list.raw), "memory_search_result", null);
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(recordsKey));
            context.put("record.count", String.valueOf(list.items.size()));
            annotations.semantic(context, observation,
                    "gen_ai.memory.store.id", GraphAttributes.MEMORY_STORE_ID);
            writer.emitWasGeneratedBy(selection, mapping.activity, mapping.span,
                    "memory_search_result", context);
            deriveRecords(mapping, selection, list);
            return;
        }
        // Only creation, update, and upsert map record content here. Other memory
        // operations are represented by their Activity metadata.
        if (!"create_memory".equals(operation) && !"update_memory".equals(operation)
                && !"upsert_memory".equals(operation)) {
            return;
        }
        if (!observation.has(recordsKey)) {
            return;
        }
        Content.ObjectList list =
                Content.ObjectList.of(observation.get(recordsKey));
        if (list.malformed) {
            // The undecodable record list is still input to the memory operation.
            writer.emitUnparsed(mapping.activity, mapping.span, list.raw,
                    "memory_record", observation.source(recordsKey), false);
            return;
        }
        // Treat each supplied record as input to the memory write operation.
        for (int i = 0; i < list.items.size(); i++) {
            Object record = list.items.get(i);
            Entity entity = writer.emitEntity(mapping.span,
                    Values.valueToString(
                            Content.withoutQuerySpecificFields(record)));
            Map<String, String> context = new LinkedHashMap<>();
            context.put(GraphAttributes.SOURCE, observation.source(recordsKey));
            context.put("record.index", String.valueOf(i));
            AnnotationPolicy.put(context, "record.id",
                    Content.identifierOf(record));
            writer.emitUsed(mapping.activity, entity, mapping.span, "memory_record",
                    context);
        }
    }

    /** Links a memory-search result list to its existing records with derivation edges. */
    private void deriveRecords(MappingContext mapping, Entity selection,
            Content.ObjectList list) {
        // Keep search scores and list positions on edges, outside record identity.
        for (int i = 0; i < list.items.size(); i++) {
            Object record = list.items.get(i);
            Entity entity = writer.emitEntity(mapping.span,
                    Values.valueToString(
                            Content.withoutQuerySpecificFields(record)));
            Map<String, String> derivation = new LinkedHashMap<>();
            derivation.put(GraphAttributes.ROLE, "memory_record");
            derivation.put("record.index", String.valueOf(i));
            AnnotationPolicy.put(derivation, "record.id",
                    Content.identifierOf(record));
            AnnotationPolicy.put(derivation, "record.score",
                    Content.scoreOf(record));
            writer.emitWasDerivedFrom(selection, entity, derivation);
        }
    }
}
