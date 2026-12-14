package com.dozzer.config;

import com.dozzer.service.impl.DocumentoFormatoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

// Al arrancar: renumera y completa los formatos anteriores que la migración 0043 marcó (una sola vez)
@Component
public class FormatosAnteriores implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(FormatosAnteriores.class);

    @Autowired private DocumentoFormatoService documentoFormatoService;

    // Se muestra en /api/salud para comprobar desde fuera que ya corrió
    public static volatile String estado = "pendiente";

    @Override
    public void run(String... args) {
        try {
            int n = documentoFormatoService.actualizarFormatosAnteriores();
            if (n > 0) log.info("Formatos anteriores renumerados: {}", n);
            estado = n > 0 ? "renumerados " + n : "al corriente";
        } catch (Exception e) {
            estado = "error: " + e.getClass().getSimpleName();
            // No impide que el sistema arranque; quedan marcados y se reintenta en el siguiente arranque
            log.error("No se pudieron renumerar los formatos anteriores", e);
        }
    }
}
