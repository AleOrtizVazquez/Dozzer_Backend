package com.dozzer.controller;

import com.dozzer.service.impl.ResguardoVehicularService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

// Pestaña "Resguardo vehicular": vehículos de cada titular, su resguardo y sus firmas
@RestController
@RequestMapping("/api/resguardos-vehiculares")
@PreAuthorize("hasRole('ADMIN') or hasRole('FLOTA') or hasAuthority('VEHICULOS_ADMINISTRAR')")
public class ResguardoVehicularController {

    @Autowired
    private ResguardoVehicularService service;

    @GetMapping
    public List<Map<String, Object>> listar(@RequestParam(required = false) Long idSede) {
        return service.listar(idSede);
    }

    @GetMapping("/persona/{idPersona:\\d+}")
    public Map<String, Object> dePersona(@PathVariable Long idPersona) {
        return service.dePersona(idPersona);
    }

    // { firmaResguardante, firmaRecursos, firmaResponsable } o { papel: true }
    @PostMapping("/{idDocumento:\\d+}/firmar")
    public Map<String, Object> firmar(@PathVariable Long idDocumento, @RequestBody Map<String, Object> datos) {
        return service.firmar(idDocumento, datos);
    }
}
