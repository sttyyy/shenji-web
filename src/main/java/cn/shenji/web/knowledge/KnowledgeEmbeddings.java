package cn.shenji.web.knowledge;

import java.io.IOException;
import org.springframework.ai.embedding.*;
import org.springframework.ai.document.Document;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class KnowledgeEmbeddings {
    private static final Pattern TERMS = Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}_-]+");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Z][A-Z0-9_]{1,100}");
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "[::1]", "::1");
    private static final int MAX_RESPONSE = 6 * 1024 * 1024;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json = new JsonMapper();
    private final Environment environment;

    KnowledgeEmbeddings(Environment environment) {
        this.environment = environment;
    }

    static Set<String> terms(String value) {
        Set<String> result = new LinkedHashSet<>();
        var words = TERMS.matcher(value.toLowerCase(Locale.ROOT));
        while (words.find()) {
            String word = words.group();
            int[] characters = word.codePoints().toArray();
            if (characters.length > 1 && Character.UnicodeScript.of(characters[0]) == Character.UnicodeScript.HAN) {
                for (int index = 0; index + 1 < characters.length; index++) {
                    result.add(new String(characters, index, 2));
                }
            } else {
                result.add(word);
            }
        }
        return result;
    }

    static void validateRef(String ref, boolean required) {
        if ((required || !ref.isEmpty()) && !ENV_NAME.matcher(ref).matches()) {
            throw new IllegalArgumentException("嵌入配置使用大写环境变量名");
        }
    }

    Batch embed(KnowledgeService.Settings settings, List<String> inputs) {
        if ("none".equals(settings.provider())) {
            return new Batch(null, List.of(), false);
        }
        if ("mock".equals(settings.provider())) {
            return new Batch("mock-v1:" + settings.model(), inputs.stream().map(KnowledgeEmbeddings::mockVector).toList(),
                    false);
        }
        try {
            URI endpoint = endpoint(settings.endpointEnv());
            String credential = settings.apiKeyEnv().isEmpty() ? "" : environment.getProperty(settings.apiKeyEnv(), "");
            if (!settings.apiKeyEnv().isEmpty() && credential.isBlank()) {
                return new Batch(null, List.of(), true);
            }
            List<double[]> vectors = new ArrayList<>();
            EmbeddingModel model = new RemoteModel(endpoint, credential, settings.model());
            for (int start = 0; start < inputs.size(); start += 24) {
                for (float[] row : model.embed(inputs.subList(start, Math.min(start + 24, inputs.size())))) {
                    double[] vector = new double[row.length];
                    for (int i=0;i<row.length;i++) vector[i]=row[i];
                    vectors.add(vector);
                }
            }
            String source = settings.model() + "\n" + endpoint;
            String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.getBytes(StandardCharsets.UTF_8)));
            return new Batch("http-v1:" + key, List.copyOf(vectors), false);
        } catch (RuntimeException | NoSuchAlgorithmException e) {
            return new Batch(null, List.of(), true);
        }
    }

    private final class RemoteModel implements EmbeddingModel {
        private final URI uri;
        private final String key, model;
        RemoteModel(URI uri,String key,String model){this.uri=uri;this.key=key;this.model=model;}
        public float[] embed(Document document){return embed(document.getText());}
        public EmbeddingResponse call(EmbeddingRequest input) {
            try {
                var rows = request(uri,key,model,input.getInstructions());
                List<Embedding> output=new ArrayList<>();
                for(double[] row:rows){
                    float[] vector=new float[row.length];
                    for(int i=0;i<row.length;i++) vector[i]=(float)row[i];
                    output.add(new Embedding(vector,output.size()));
                }
                return new EmbeddingResponse(output);
            } catch(InterruptedException e){
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } catch(IOException e){throw new IllegalStateException(e);}
        }
    }

    private URI endpoint(String ref) {
        URI value = URI.create(environment.getRequiredProperty(ref));
        String host = value.getHost();
        boolean schemeAllowed = "https".equalsIgnoreCase(value.getScheme())
                || ("http".equalsIgnoreCase(value.getScheme()) && host != null && LOOPBACK.contains(host));
        if (!schemeAllowed || host == null || value.getUserInfo() != null
                || value.getQuery() != null || value.getFragment() != null) {
            throw new IllegalArgumentException("嵌入端点配置无效");
        }
        return value;
    }

    private List<double[]> request(URI endpoint, String credential, String model, List<String> inputs)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("model", model, "input", inputs))));
        if (!credential.isBlank()) {
            request.header("Authorization", "Bearer " + credential);
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("Embedding response unavailable");
            }
            byte[] bytes = stream.readNBytes(MAX_RESPONSE + 1);
            if (bytes.length > MAX_RESPONSE) {
                throw new IOException("Embedding response exceeds limit");
            }
            JsonNode data = json.readTree(bytes).path("data");
            if (!data.isArray() || data.size() != inputs.size()) {
                throw new IOException("Embedding response has unexpected row count");
            }
            double[][] vectors = new double[inputs.size()][];
            for (JsonNode item : data) {
                int index = item.path("index").asInt(-1);
                JsonNode embedding = item.path("embedding");
                if (index < 0 || index >= vectors.length || vectors[index] != null || !embedding.isArray()
                        || embedding.size() == 0 || embedding.size() > 4096) {
                    throw new IOException("Embedding response has unexpected shape");
                }
                double[] vector = new double[embedding.size()];
                for (int column = 0; column < vector.length; column++) {
                    double number = embedding.get(column).asDouble(Double.NaN);
                    if (!Double.isFinite(number)) {
                        throw new IOException("Embedding response contains a nonnumeric value");
                    }
                    vector[column] = number;
                }
                vectors[index] = vector;
            }
            return List.of(vectors);
        }
    }

    private static double[] mockVector(String value) {
        double[] vector = new double[96];
        for (String term : terms(value)) {
            vector[Math.floorMod(term.hashCode(), vector.length)]++;
        }
        return vector;
    }

    static double similarity(double[] left, double[] right) {
        if (left.length != right.length) {
            return 0;
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int index = 0; index < left.length; index++) {
            dot += left[index] * right[index];
            leftNorm += left[index] * left[index];
            rightNorm += right[index] * right[index];
        }
        double value = dot / Math.sqrt(leftNorm * rightNorm);
        return Double.isFinite(value) ? Math.max(0, Math.min(1, value)) : 0;
    }

    record Batch(String key, List<double[]> vectors, boolean failed) {}
}
