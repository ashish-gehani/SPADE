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
package spade.reporter.agentic.semconv;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Defines the OpenTelemetry GenAI attribute names, event names, and content
 * types used by the reporter.
 *
 * <p>These definitions follow the revision identified by {@link #SPECIFICATION}.
 * The conformance test fixtures use the same revision to check the reporter's
 * mappings.
 *
 * <p>When changing revisions, update the definitions and fixture revision,
 * regenerate the fixtures, and review any required mapping changes.
 */
public final class Conventions {

    /**
     * Source repository for the implemented GenAI conventions.
     */
    static final String SPECIFICATION_REPOSITORY =
            "https://github.com/open-telemetry/semantic-conventions-genai";
    /** Commit defining the supported convention revision. */
    static final String SPECIFICATION_COMMIT =
            "67dff024110be5bd9f318006e733f4078e0f4c97";
    /** Date of the supported convention revision. */
    static final String SPECIFICATION_DATE = "2026-08-27";
    /** Convention identifier combining the repository name and pinned commit. */
    static final String SPECIFICATION =
            "semantic-conventions-genai@" + SPECIFICATION_COMMIT;

    private Conventions() {
    }

    // Attribute and event names.

    /** Attribute identifying the operation, also used as its semantic-view key. */
    public static final String OPERATION_NAME = "gen_ai.operation.name";

    public static final String SYSTEM_INSTRUCTIONS = "gen_ai.system_instructions";
    public static final String INPUT_MESSAGES = "gen_ai.input.messages";
    public static final String OUTPUT_MESSAGES = "gen_ai.output.messages";
    public static final String TOOL_DEFINITIONS = "gen_ai.tool.definitions";
    public static final String TOOL_CALL_ARGUMENTS = "gen_ai.tool.call.arguments";
    public static final String TOOL_CALL_RESULT = "gen_ai.tool.call.result";
    public static final String RETRIEVAL_DOCUMENTS = "gen_ai.retrieval.documents";
    public static final String RETRIEVAL_QUERY_TEXT = "gen_ai.retrieval.query.text";
    public static final String MEMORY_RECORDS = "gen_ai.memory.records";
    public static final String MEMORY_QUERY_TEXT = "gen_ai.memory.query.text";

    public static final String TOOL_CALL_ID = "gen_ai.tool.call.id";
    public static final String TOOL_NAME = "gen_ai.tool.name";
    public static final String RESPONSE_ID = "gen_ai.response.id";
    public static final String PREVIOUS_RESPONSE_ID = "gen_ai.request.previous_response.id";
    public static final String PROVIDER_NAME = "gen_ai.provider.name";
    public static final String CONVERSATION_ID = "gen_ai.conversation.id";
    public static final String AGENT_ID = "gen_ai.agent.id";
    public static final String AGENT_NAME = "gen_ai.agent.name";
    public static final String AGENT_VERSION = "gen_ai.agent.version";
    public static final String AGENT_DESCRIPTION = "gen_ai.agent.description";

    /** Attribute prefix followed by the name of a prompt-template variable. */
    public static final String PROMPT_VARIABLE_PREFIX = "gen_ai.prompt.variable.";

    /** Event for model request and response details. */
    public static final String INFERENCE_DETAILS_EVENT =
            "gen_ai.client.inference.operation.details";
    /** Event reporting an evaluation result. */
    public static final String EVALUATION_RESULT_EVENT = "gen_ai.evaluation.result";
    /** Event reporting an error during a GenAI operation. */
    public static final String OPERATION_EXCEPTION_EVENT = "gen_ai.client.operation.exception";

    /**
     * Content attributes declared as {@code any} by the supported conventions.
     *
     * <p>These attributes may contain structured OTLP values or JSON strings
     * representing the same content. JSON decoding is appropriate for these
     * fields; text attributes such as {@code gen_ai.retrieval.query.text}
     * retain their literal value even when they look like JSON.
     */
    static final Set<String> ANY_TYPED_ATTRIBUTES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    SYSTEM_INSTRUCTIONS, INPUT_MESSAGES, OUTPUT_MESSAGES,
                    TOOL_DEFINITIONS, TOOL_CALL_ARGUMENTS, TOOL_CALL_RESULT,
                    RETRIEVAL_DOCUMENTS, MEMORY_RECORDS)));

    // Activity annotation fields.

    /**
     * Metadata selected for Activity annotations, including operation identity,
     * model configuration, agent and tool identifiers, and response status.
     *
     * <p>These fields describe operations and help correlate them. Input and
     * output payloads are mapped separately as Entities.
     */
    public static final List<String> PUBLIC_ACTIVITY_ATTRIBUTES = Collections.unmodifiableList(
            Arrays.asList(
                    OPERATION_NAME,
                    PROVIDER_NAME,
                    RESPONSE_ID,
                    PREVIOUS_RESPONSE_ID,
                    CONVERSATION_ID,
                    "gen_ai.response.status",
                    "error.type",
                    AGENT_ID,
                    AGENT_NAME,
                    AGENT_VERSION,
                    AGENT_DESCRIPTION,
                    TOOL_NAME,
                    TOOL_CALL_ID,
                    "gen_ai.tool.description",
                    "gen_ai.tool.type",
                    "gen_ai.workflow.name",
                    "gen_ai.data_source.id",
                    "gen_ai.retrieval.top_k",
                    "gen_ai.memory.store.id",
                    "gen_ai.memory.record.id",
                    "gen_ai.memory.record.count",
                    "gen_ai.request.model",
                    "gen_ai.response.model",
                    "gen_ai.output.type",
                    "gen_ai.response.finish_reasons",
                    "gen_ai.request.choice.count",
                    "gen_ai.request.seed",
                    "gen_ai.request.temperature",
                    "gen_ai.request.top_p",
                    "gen_ai.request.top_k",
                    "gen_ai.request.max_tokens",
                    "gen_ai.request.stop_sequences",
                    "gen_ai.request.frequency_penalty",
                    "gen_ai.request.presence_penalty",
                    "gen_ai.request.reasoning.level",
                    "gen_ai.request.encoding_formats",
                    "gen_ai.embeddings.dimension.count",
                    "gen_ai.conversation.compacted",
                    "gen_ai.prompt.name",
                    "gen_ai.prompt.version"));

    /**
     * Additional Activity annotations emitted when {@code reportInternals=true},
     * including server details, streaming settings, token counts, and response
     * timing.
     *
     * <p>The usage names follow the pinned conventions. The compatibility layer
     * handles legacy names such as {@code gen_ai.usage.prompt_tokens} and
     * {@code gen_ai.usage.completion_tokens}.
     */
    public static final List<String> INTERNAL_ACTIVITY_ATTRIBUTES =
            Collections.unmodifiableList(
                Arrays.asList(
                    "gen_ai.request.stream",
                    "gen_ai.request.stream_cursor",
                    "server.address",
                    "server.port",
                    "gen_ai.usage.input_tokens",
                    "gen_ai.usage.output_tokens",
                    "gen_ai.usage.cache_read.input_tokens",
                    "gen_ai.usage.cache_write.input_tokens",
                    "gen_ai.usage.reasoning.output_tokens",
                    "gen_ai.usage.text.input_tokens",
                    "gen_ai.usage.image.input_tokens",
                    "gen_ai.usage.audio.input_tokens",
                    "gen_ai.usage.text.output_tokens",
                    "gen_ai.usage.image.output_tokens",
                    "gen_ai.usage.audio.output_tokens",
                    "gen_ai.usage.text.cache_read.input_tokens",
                    "gen_ai.usage.image.cache_read.input_tokens",
                    "gen_ai.usage.audio.cache_read.input_tokens",
                    "gen_ai.response.time_to_first_chunk"));

    // Message part types.

    /**
     * Message part types defined by the supported GenAI JSON schemas.
     *
     * <p>Mappers preserve unrecognized parts with their original content and
     * position and mark them as unmapped.
     */
    public static final String PART_TEXT = "text";
    public static final String PART_REASONING = "reasoning";
    public static final String PART_TOOL_CALL = "tool_call";
    public static final String PART_TOOL_CALL_RESPONSE = "tool_call_response";
    public static final String PART_SERVER_TOOL_CALL = "server_tool_call";
    public static final String PART_SERVER_TOOL_CALL_RESPONSE = "server_tool_call_response";
    public static final String PART_BLOB = "blob";
    public static final String PART_FILE = "file";
    public static final String PART_URI = "uri";
    public static final String PART_COMPACTION = "compaction";

    static final Set<String> KNOWN_PART_TYPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    PART_TEXT, PART_REASONING, PART_TOOL_CALL, PART_TOOL_CALL_RESPONSE,
                    PART_SERVER_TOOL_CALL, PART_SERVER_TOOL_CALL_RESPONSE,
                    PART_BLOB, PART_FILE, PART_URI, PART_COMPACTION)));
}
