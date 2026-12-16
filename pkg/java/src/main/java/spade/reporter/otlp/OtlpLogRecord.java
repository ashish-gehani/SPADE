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
package spade.reporter.otlp;

import java.util.Map;

/**
 * One OpenTelemetry log record, decoded from an OTLP-JSON {@code LogsData} line.
 *
 * <p>Log records are not mapped to provenance by themselves. A framework that
 * places the content of its operations in log records rather than on its spans
 * can have that content joined to the spans it belongs to (see the
 * compatibility layer). The trace and span IDs are those the record was
 * emitted under, which need not be the span of the operation it describes.
 */
public class OtlpLogRecord {
    public String traceId;
    public String spanId;
    /** Event time; the observed time when the event time is absent. */
    public long timeUnixNano;
    public String scopeName;
    public String scopeVersion;
    public Map<String, Object> typedAttributes;
    public Map<String, Object> resourceTypedAttributes;
    /** The record body: a string, a structured value, or null. */
    public Object body;
}
