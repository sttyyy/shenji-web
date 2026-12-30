package cn.shenji.web.model;

import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class ModelController {
    private final ModelService models;

    ModelController(ModelService models) {
        this.models = models;
    }

    @GetMapping("/models")
    List<ModelService.ModelInfo> models() {
        return models.list();
    }

    @GetMapping("/settings/model")
    Map<String, Object> settings() {
        return Map.of("modelId", models.defaultId(), "interactiveModelId", models.interactiveDefaultId(),
                "availableModels", models.list());
    }

    @PutMapping("/settings/model")
    Map<String, Object> configure(@RequestBody ModelSelection body) {
        models.configure(body.modelId());
        return settings();
    }

    @PutMapping("/models/{id}")
    ModelService.ModelInfo save(@PathVariable String id, @RequestBody ModelService.ModelInput input) {
        return models.save(id, input);
    }

    @DeleteMapping("/models/{id}")
    Map<String, Object> delete(@PathVariable String id) {
        models.remove(id);
        return settings();
    }

    @PostMapping("/models/{id}/discover")
    List<ModelService.RemoteModel> discover(@PathVariable String id, @RequestBody(required = false) ModelService.ModelInput input) {
        return models.discover(id, input);
    }

    @GetMapping("/models/{id}/discover")
    List<ModelService.RemoteModel> discover(@PathVariable String id) {
        return models.discover(id, null);
    }

    @PostMapping("/models/{id}/test")
    Map<String, Object> test(@PathVariable String id) {
        String prompt = ModelService.LOCAL_ID.equals(id) ? "__health_check__" : "连接测试。仅回复 OK。";
        return Map.of("ok", true, "modelId", id, "message", models.answer(id, prompt));
    }

    record ModelSelection(String modelId) {}
}
