package com.dozzer.controller;

import com.dozzer.config.FormatosAnteriores;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

// Respuesta mínima y pública: sirve para "despertar" el servidor y para el mantenimiento automático (keep-alive).
// No consulta la base ni devuelve datos del sistema.
@RestController
public class SaludController {

    @Autowired(required = false) private BuildProperties build;

    @GetMapping("/api/salud")
    public Map<String, Object> salud() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        // "v" = fecha y hora (UTC) en que se compiló la versión publicada: cambia sola en cada deploy
        r.put("v", build != null && build.getTime() != null ? build.getTime().toString() : "sin-dato");
        // Renumeración de los formatos anteriores: pendiente / hecha / error
        r.put("formatos", FormatosAnteriores.estado);
        return r;
    }
}
