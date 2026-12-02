import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A minimal stdio MCP server for McpClientSupportTest, run with Java's single-file source launcher
 * (no build step): one JSON-RPC message per line on stdin, one reply per request on stdout. It
 * declines LangChain4j's server/discover probe, as a real server does, and offers one tool, echo.
 */
public class FakeStdioMcpServer {

  private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\"[^\"]*\"|-?\\d+)");
  private static final Pattern METHOD = Pattern.compile("\"method\"\\s*:\\s*\"([^\"]*)\"");

  public static void main(String[] args) throws Exception {
    BufferedReader in =
        new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line;
    while ((line = in.readLine()) != null) {
      Matcher id = ID.matcher(line);
      Matcher method = METHOD.matcher(line);
      if (!id.find() || !method.find()) {
        continue; // a notification: no reply
      }
      String head = "{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",";
      String body =
          switch (method.group(1)) {
            case "server/discover" -> "\"error\":{\"code\":-32601,\"message\":\"Method not found\"}";
            case "initialize" ->
                "\"result\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},"
                    + "\"serverInfo\":{\"name\":\"fake\",\"version\":\"1.0\"}}";
            case "tools/list" ->
                "\"result\":{\"tools\":[{\"name\":\"echo\",\"description\":\"Echoes\","
                    + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]}";
            default -> "\"result\":{}";
          };
      System.out.println(head + body + "}");
      System.out.flush();
    }
  }
}
