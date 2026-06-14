package com.lantz.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Parses SSE ({@code text/event-stream}) response bodies for the Streamable HTTP MCP transport.
 *
 * <p>The MCP Streamable HTTP transport may answer a POST with an SSE stream rather than a plain
 * JSON object; this helper recovers the embedded JSON-RPC message.
 */
final class SseSupport {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private SseSupport() {}

  /**
   * Extracts the JSON-RPC message from an SSE response body.
   *
   * <p>Each event's {@code data:} lines are concatenated per the SSE spec; the first event whose
   * data parses as a JSON-RPC message (has {@code jsonrpc}, {@code result}, {@code error}, or
   * {@code id}) is returned. If none is found the raw body is returned unchanged, so the caller's
   * error handling can surface it.
   *
   * @param body the raw SSE response body
   * @return the embedded JSON-RPC message, or {@code body} if none was found
   */
  static String extractSseJson(final String body) {
    final StringBuilder data = new StringBuilder();
    String found = null;
    // Trailing newline guarantees the final event is flushed inside the loop.
    for (final String rawLine : (body + "\n").split("\n", -1)) {
      final String line =
          rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
      if (line.isEmpty()) {
        if (found == null) {
          found = tryJsonRpc(data.toString());
        }
        data.setLength(0);
      } else if (line.startsWith("data:")) {
        if (data.length() > 0) {
          data.append('\n');
        }
        data.append(line.substring("data:".length()).stripLeading());
      }
    }
    return found != null ? found : body;
  }

  /**
   * Returns {@code candidate} if it parses as a JSON-RPC message, otherwise {@code null}.
   *
   * @param candidate the accumulated SSE event data
   * @return the candidate if it is a JSON-RPC message, else {@code null}
   */
  private static String tryJsonRpc(final String candidate) {
    String result = null;
    if (!candidate.isBlank()) {
      try {
        final JsonNode node = MAPPER.readTree(candidate);
        if (node.has("jsonrpc") || node.has("result") || node.has("error") || node.has("id")) {
          result = candidate;
        }
      } catch (Exception ignored) {
        // not parseable JSON — not a JSON-RPC event, skip it
      }
    }
    return result;
  }
}
