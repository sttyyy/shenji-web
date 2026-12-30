package cn.shenji.web.run;

import cn.shenji.web.model.MediaController;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
class CreationController {
    private static final Map<String,String> LABELS = Map.of("ocr","图片识别","asr","语音转写","image","图片生成","tts","文字朗读");
    private final MediaController media;
    private final RunService runs;

    CreationController(MediaController media, RunService runs) {
        this.media = media;
        this.runs = runs;
    }

    @PostMapping("/api/v1/projects/{project}/creations/{kind}")
    RunRecords.RunView create(@PathVariable String project, @PathVariable String kind,
            @RequestParam(required=false) String parentRunId, @RequestParam(defaultValue="") String text,
            @RequestParam(required=false) MultipartFile file, @RequestParam boolean consent) throws Exception {
        if (!LABELS.containsKey(kind)) throw new IllegalArgumentException("未知创作类型");
        runs.checkCreation(project, parentRunId);
        var output = media.process(kind, text, file, consent);
        String prompt = "【" + LABELS.get(kind) + "】" + text;
        String value = output.get("value"), message = output.get("reply");
        if (kind.equals("ocr") || kind.equals("asr")) {
            if (!message.equals(value.strip())) message += "\n\n原始材料（仅作引用）\n" + value;
            return runs.saveCreation(project,parentRunId,prompt,kind,message,null,null,null);
        }
        Path temp = Files.createTempFile("shenji-media-", ".tmp");
        try {
            String extension = null;
            try { extension = download(value, temp, kind.equals("image")); }
            catch (IOException | IllegalArgumentException ignored) { /* Preserve provider link on failed archive. */ }
            return runs.saveCreation(project,parentRunId,prompt,kind,message,extension == null ? null : temp,
                    extension, extension == null ? value : null);
        } finally { Files.deleteIfExists(temp); }
    }

    private String download(String url, Path path, boolean image) throws Exception {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) || uri.getHost()==null ||
                !uri.getHost().endsWith(".aliyuncs.com") || uri.getPort()!=-1) return null;
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET().build();
        var response = HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode()!=200) return null;
            byte[] bytes = stream.readNBytes(25*1024*1024+1);
            if (bytes.length<12 || bytes.length>25*1024*1024) return null;
            String ext = image ? (bytes[0]==(byte)137 && bytes[1]=='P' ? "png" :
                    bytes[0]==(byte)255 && bytes[1]==(byte)216 ? "jpg" : null) :
                    (bytes[0]=='R' && bytes[8]=='W' ? "wav" : bytes[0]=='I' || bytes[0]==(byte)255 ? "mp3" : null);
            if (ext!=null) Files.write(path,bytes);
            return ext;
        }
    }
}
