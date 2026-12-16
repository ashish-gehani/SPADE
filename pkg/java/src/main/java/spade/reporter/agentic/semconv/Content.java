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

import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

import spade.reporter.otlp.Values;

/**
 * Decodes span content attributes into messages, parts, and ordered lists.
 *
 * <p>Attributes declared {@code any} may contain structured values or JSON
 * strings representing the same content. Both forms decode to the same
 * structure.
 *
 * <p>Message and part positions are retained separately from their content so
 * mappers can record them on provenance edges without changing content identity.
 * Message metadata, such as role and finish reason, is also retained.
 *
 * <p>Unknown part types and values that do not match the expected structure
 * are retained so mappers can record the original content without interpreting
 * it.
 */
public final class Content {

    private Content() {
    }

    /**
     * Decodes one JSON string layer, retaining the original value if parsing
     * fails. Values that are already structured are returned unchanged.
     *
     * <p>Use only for attributes declared {@code any}. Applying this to a text
     * attribute could reinterpret literal text that happens to look like JSON.
     */
    public static Object structured(Object value) {
        if (value instanceof String) {
            Object parsed = Values.parseJson((String) value);
            return parsed == null ? value : parsed;
        }
        return value;
    }

    /**
     * Returns true for Java or JSON null, or an empty string.
     * Empty arrays and objects count as present.
     */
    public static boolean absent(Object value) {
        if (value == null || value == JSONObject.NULL) {
            return true;
        }
        return value instanceof String && ((String) value).isEmpty();
    }

    /** A message or instruction part, with its list position and reported type. */
    public static final class Part {
        public final int index;
        public final String type;
        public final JSONObject object;
        /** Original value of a non-object part; null when the part is an object. */
        public final Object opaque;

        private Part(int index, String type, JSONObject object, Object opaque) {
            this.index = index;
            this.type = type;
            this.object = object;
            this.opaque = opaque;
        }

        static Part of(int index, Object value) {
            if (value instanceof JSONObject) {
                JSONObject object = (JSONObject) value;
                String type = object.optString("type", "");
                return new Part(index, type, object, null);
            }
            return new Part(index, "", null, value);
        }

        public boolean isStructured() {
            return object != null;
        }

        /** Returns whether the part type is defined by the supported GenAI schemas. */
        boolean isKnown() {
            return object != null && Conventions.KNOWN_PART_TYPES.contains(type);
        }

        public Object get(String key) {
            return object == null ? null : object.opt(key);
        }

        public String string(String key) {
            Object value = get(key);
            if (value == null || value == JSONObject.NULL) {
                return null;
            }
            return value instanceof String ? (String) value : Values.valueToString(value);
        }

        /** Returns the original part, including content whose structure is not recognized. */
        Object raw() {
            return object != null ? object : opaque;
        }
    }

    /**
     * A message and its position in the input or output message list.
     * For output messages, the index also identifies the response candidate.
     */
    public static final class Message {
        public final int index;
        public final String role;
        public final String name;
        public final String finishReason;
        public final List<Part> parts;
        /** Original value when the message is not an object with a parts array. */
        public final Object opaque;

        private Message(int index, String role, String name, String finishReason,
                List<Part> parts, Object opaque) {
            this.index = index;
            this.role = role;
            this.name = name;
            this.finishReason = finishReason;
            this.parts = parts;
            this.opaque = opaque;
        }

        public boolean isStructured() {
            return opaque == null;
        }

        static Message of(int index, Object value) {
            if (!(value instanceof JSONObject)) {
                return new Message(index, null, null, null, new ArrayList<Part>(), value);
            }
            JSONObject object = (JSONObject) value;
            Object partsValue = object.opt("parts");
            if (!(partsValue instanceof JSONArray)) {
                // A message requires a parts array. Preserve the whole object
                // when that array is missing or has the wrong type.
                return new Message(index, optString(object, "role"),
                        optString(object, "name"), optString(object, "finish_reason"),
                        new ArrayList<Part>(), object);
            }
            JSONArray array = (JSONArray) partsValue;
            List<Part> parts = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                parts.add(Part.of(i, array.opt(i)));
            }
            return new Message(index, optString(object, "role"), optString(object, "name"),
                    optString(object, "finish_reason"), parts, null);
        }
    }

    /**
     * An ordered message list, with the original input retained if it is not
     * an array after decoding.
     *
     * <p>A non-array input sets {@code malformed} and leaves {@code messages}
     * empty. The mapper can then record {@code raw} as unparsed content.
     */
    public static final class MessageList {
        public final List<Message> messages;
        public final boolean malformed;
        public final Object raw;

        private MessageList(List<Message> messages, boolean malformed, Object raw) {
            this.messages = messages;
            this.malformed = malformed;
            this.raw = raw;
        }

        public static MessageList of(Object attributeValue) {
            Object value = structured(attributeValue);
            if (!(value instanceof JSONArray)) {
                return new MessageList(new ArrayList<Message>(), true, attributeValue);
            }
            JSONArray array = (JSONArray) value;
            List<Message> messages = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                messages.add(Message.of(i, array.opt(i)));
            }
            return new MessageList(messages, false, value);
        }
    }

    /**
     * An ordered list of parts from {@code gen_ai.system_instructions}.
     * Entries are decoded directly as parts, without a containing message.
     */
    public static final class InstructionList {
        public final List<Part> parts;
        public final boolean malformed;
        public final Object raw;

        private InstructionList(List<Part> parts, boolean malformed, Object raw) {
            this.parts = parts;
            this.malformed = malformed;
            this.raw = raw;
        }

        public static InstructionList of(Object attributeValue) {
            Object value = structured(attributeValue);
            if (!(value instanceof JSONArray)) {
                return new InstructionList(new ArrayList<Part>(), true, attributeValue);
            }
            JSONArray array = (JSONArray) value;
            List<Part> parts = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                parts.add(Part.of(i, array.opt(i)));
            }
            return new InstructionList(parts, false, value);
        }
    }

    /**
     * An ordered list used for tool definitions, retrieval documents, or memory
     * records. Items are retained without validating their structure; mappers
     * use their list positions for provenance edge annotations.
     */
    public static final class ObjectList {
        public final List<Object> items;
        public final boolean malformed;
        public final Object raw;

        private ObjectList(List<Object> items, boolean malformed, Object raw) {
            this.items = items;
            this.malformed = malformed;
            this.raw = raw;
        }

        public static ObjectList of(Object attributeValue) {
            Object value = structured(attributeValue);
            if (!(value instanceof JSONArray)) {
                return new ObjectList(new ArrayList<Object>(), true, attributeValue);
            }
            JSONArray array = (JSONArray) value;
            List<Object> items = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                items.add(array.opt(i));
            }
            return new ObjectList(items, false, value);
        }
    }

    /**
     * Removes the top-level {@code score} and {@code rank} fields from a
     * retrieval document or memory record, leaving the original object unchanged.
     *
     * <p>These fields describe a particular search result. Excluding them from
     * content hashing lets otherwise identical items share an Entity across
     * searches. Mappers record the score and rank on the corresponding edges.
     */
    public static Object withoutQuerySpecificFields(Object item) {
        if (!(item instanceof JSONObject)) {
            return item;
        }
        JSONObject source = (JSONObject) item;
        if (!source.has("score") && !source.has("rank")) {
            return source;
        }
        JSONObject copy = new JSONObject();
        for (java.util.Iterator<?> keys = source.keys(); keys.hasNext();) {
            String key = String.valueOf(keys.next());
            if (!"score".equals(key) && !"rank".equals(key)) {
                Values.putJson(copy, key, source.opt(key));
            }
        }
        return copy;
    }

    public static String optString(JSONObject object, String key) {
        Object value = object.opt(key);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        String text = value instanceof String ? (String) value
                : Values.valueToString(value);
        return text.isEmpty() ? null : text;
    }

    /** Returns the item's id as text, or {@code null} if no nonempty id is available. */
    public static String identifierOf(Object item) {
        return item instanceof JSONObject ? optString((JSONObject) item, "id") : null;
    }

    /** Returns the item's score as text, or {@code null} if no nonempty score is available. */
    public static String scoreOf(Object item) {
        return item instanceof JSONObject ? optString((JSONObject) item, "score") : null;
    }
}
