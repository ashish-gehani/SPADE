/*
 --------------------------------------------------------------------------------
 SPADE - Support for Provenance Auditing in Distributed Environments.
 Copyright (C) 2026 SRI International

 This program is free software: you can redistribute it and/or
 modify it under the terms of the GNU General Public License as
 published by the Free Software Foundation, either version 3 of the
 License, or (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with this program. If not, see <http://www.gnu.org/licenses/>.
 --------------------------------------------------------------------------------
 */
package spade.reporter;

import java.util.Map;

import spade.reporter.agentic.SpanMapper;
import spade.reporter.otlp.OtlpLogRecord;
import spade.reporter.otlp.OtlpSpan;

/**
 * Maps OpenTelemetry spans from agentic frameworks to W3C PROV vertices and
 * edges.
 *
 * <p>Mapping operates on a
 * {@link spade.reporter.agentic.semconv.SemanticView SemanticView}, a shared
 * internal representation based on OpenTelemetry GenAI conventions. Native
 * GenAI telemetry supplies semantic fields such as {@code gen_ai.operation.name}
 * and {@code gen_ai.tool.name} directly. Compatibility normalizers translate
 * supported framework-specific attributes and events into the same representation,
 * allowing the mapper to apply common provenance rules across frameworks.
 *
 * <p>The semantic view records the source of each value and whether it was
 * reported directly or derived by a normalizer. It also carries information
 * needed to connect spans, including parent references across traces. The
 * original span remains unchanged.
 *
 * <p>Incoming spans need not contain {@code gen_ai.*} attributes. Spans using
 * supported GenAI conventions are mapped directly; other supported formats
 * require a compatibility normalizer. The supported convention version is
 * recorded in {@link spade.reporter.agentic.semconv.Conventions Conventions}.
 * Spans whose operation cannot be identified are recorded as Activities with
 * {@code activity.kind=UNKNOWN}.
 *
 * <p>Graph annotation names are independent of the internal semantic keys.
 * By default, annotations use consistent names across frameworks, such as
 * {@code operation.name} and {@code tool.call.id}. When
 * {@code nativeVocabulary=true}, annotations use the original telemetry names
 * for values taken directly from reported scalar fields. Derived values may
 * guide mapping but are not presented as directly reported framework fields.
 *
 * <p>The mapper distinguishes content creation from retrieval or forwarding.
 * An operation's reported output is not necessarily content it created.
 * The following rules use shared semantic operation names, which may differ
 * from the framework's span names:
 *
 * <ul>
 *   <li>{@code retrieval}: generates a result set containing existing documents;
 *       it is not recorded as generating the documents themselves.</li>
 *   <li>{@code fetch_response}: fetches a response from an earlier model call;
 *       it is not recorded as generating new model output.</li>
 *   <li>{@code search_memory}: generates a result set containing existing memory
 *       records; it is not recorded as generating those records.</li>
 *   <li>{@code invoke_agent} and {@code invoke_workflow}: may return content
 *       produced by a model or tool they invoked. The graph records that content
 *       as forwarded without attributing its creation to the enclosing agent or
 *       workflow.</li>
 *   <li>{@code embeddings}: records operation metadata only. The supported
 *       generic conventions do not define input-content or output-vector fields,
 *       so the mapper adds no input or vector Entities.</li>
 * </ul>
 *
 * <p>Within a trace, payloads with identical canonical content share an Entity.
 * Occurrence-specific details, such as message position, tool-call association,
 * and retrieval rank, are attached to edges and reported only when
 * {@code reportInternals=true}. This preserves content identity while
 * distinguishing its individual occurrences.
 *
 * <p>The mapper maintains bounded state to connect related spans, such as a
 * tool call and its execution. Disabling this state or evicting an entry may
 * prevent those connections from being recorded. Activities, payloads, and
 * reported parent relationships are still recorded.
 *
 * @author Raffay Atiq
 */
public class Agentic extends Otel {

    private SpanMapper mapper;

    @Override
    protected void applyConfig(Map<String, String> config) {
        mapper = new SpanMapper(config, this);
    }

    @Override
    protected void mapSpan(OtlpSpan span) {
        mapper.map(span);
    }

    @Override
    protected void mapLogRecord(OtlpLogRecord record) {
        mapper.mapLog(record);
    }
}
