package cn.shenji.web.knowledge;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class MilvusIndex {
    private final boolean enabled=Boolean.parseBoolean(System.getenv("SHENJI_MILVUS"));
    private final JsonMapper json=new JsonMapper();
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private static final String COLLECTION="shenji_chunks_v1";
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(MilvusIndex.class);

    private JsonNode post(String action,Map<String,Object> fields) throws Exception {
        var body=new HashMap<>(fields);
        body.put("collectionName",COLLECTION);
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:19539/v2/vectordb/"+action))
                .timeout(Duration.ofSeconds(6)).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var result=json.readTree(client.send(request,HttpResponse.BodyHandlers.ofString()).body());
        if(result.path("code").asInt(-1)!=0)throw new IllegalStateException(result.path("message").asString(""));
        return result.path("data");
    }

    private String quoted(String value){return json.writeValueAsString(value);}

    void remove(String field,String id){
        if(!enabled)return;
        try{
            if(post("collections/has",Map.of()).path("has").asBoolean())
                post("entities/delete",Map.of("filter",field+" == "+quoted(id)));
        }catch(Exception e){warn(e);}
    }

    synchronized void replace(String library,String doc,KnowledgeEmbeddings.Batch batch){
        if(!enabled)return;
        remove("doc",doc);
        if(batch.key()==null||batch.vectors().isEmpty()||batch.vectors().get(0).length!=1024)return;
        try{
            if(!post("collections/has",Map.of()).path("has").asBoolean())
                post("collections/create",Map.of("dimension",1024,"metricType","COSINE","idType","VarChar","autoId",false,"params",Map.of("max_length","128")));
            var rows=new ArrayList<Object>();
            int pos=0;
            for(double[] vector:batch.vectors()){
                rows.add(Map.of("id",doc+":"+(++pos),"doc",doc,"lib",library,"model_key",batch.key(),"vector",vector));
                if(rows.size()==64||pos==batch.vectors().size()){
                    post("entities/upsert",Map.of("data",rows));
                    rows.clear();
                }
            }
        }catch(Exception e){warn(e);}
    }

    Map<String,Double> search(List<String> libraries,KnowledgeEmbeddings.Batch batch,int count){
        if(!enabled||batch.key()==null||batch.vectors().get(0).length!=1024)return Map.of();
        try{
            var data=post("entities/search",Map.of("data",batch.vectors(),"filter",
                    "lib in "+json.writeValueAsString(libraries)+" and model_key == "+quoted(batch.key()),
                    "limit",count*5,"consistencyLevel","Strong"));
            Map<String,Double> scores=new HashMap<>();
            for(var hit:data)scores.put(hit.path("id").asString(),hit.path("distance").asDouble());
            return scores;
        }catch(Exception e){warn(e);return Map.of();}
    }

    private void warn(Exception e){
        if(e instanceof InterruptedException)Thread.currentThread().interrupt();
        log.warn("Milvus unavailable, using SQLite: {}",e.getMessage());
    }
}
