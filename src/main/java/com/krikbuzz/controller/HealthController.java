package com.krikbuzz.controller;

import com.krikbuzz.service.AiService;
import com.krikbuzz.ws.RealtimeHub;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HealthController {

    private final RealtimeHub realtimeHub;
    private final AiService aiService;

    public HealthController(RealtimeHub realtimeHub, AiService aiService) {
        this.realtimeHub = realtimeHub;
        this.aiService = aiService;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("status", "ok");
        res.put("service", "krikbuzz-live");
        res.put("aiProvider", aiService.activeProvider());
        res.put("aiModel", aiService.activeModel());
        res.put("wsClients", realtimeHub.getTotalConnectedClients());
        return res;
    }
}
