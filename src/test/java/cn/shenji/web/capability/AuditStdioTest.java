package cn.shenji.web.capability;
import java.util.*;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
class AuditStdioTest {
 @Test void live() throws Exception {
    String node=System.getenv("AUDIT_TEST_NODE");
    org.junit.jupiter.api.Assumptions.assumeTrue(node!=null);
    for(boolean money:List.of(true,false)){
      String id=money?"audit-total":"audit-days";
      String config=new JsonMapper().writeValueAsString(Map.of(id,Map.of("command",node,"args",List.of(Path.of("mcp", "audit-mcp.mjs").toAbsolutePath().toString(),id))));
      var service=new ManagedMcpStdio(new MockEnvironment().withProperty("SHENJI_MCP_STDIO_PROFILES",config));
      try(var session=service.open(id)){
        var name=session.call("tools/list",Map.of()).get("tools").get(0).get("name").asString();
        var response=session.call("tools/call",Map.of("name",name,"arguments",Map.of("values",money?List.of("0.10","0.20","-0.01"):List.of("2024-02-28","2024-03-01"))));
        assertEquals(money?"0.29":"2",response.get("content").get(0).get("text").asString());
      }
    }
 }
}
