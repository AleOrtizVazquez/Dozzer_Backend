package com.dozzer.controller;

import com.dozzer.service.impl.ResguardoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

// Pestaña "Resguardo individual": bienes de cada persona, su formato FA-04-02-02 y su firma
@RestController
@RequestMapping("/api/resguardos")
@PreAuthorize("hasRole('ADMIN') or hasAuthority('SOLICITUDES_AUTORIZAR')")
public class ResguardoController {

    @Autowired
    private ResguardoService resguardoService;

    // Personas con bienes a su cargo y el estado de su resguardo (?idSede= para una sede)
    @GetMapping
    public List<Map<String, Object>> listar(@RequestParam(required = false) Long idSede) {
        return resguardoService.listar(idSede);
    }

    // Resguardo vigente de una persona (si sus bienes cambiaron, se genera uno nuevo pendiente de firma)
    @GetMapping("/persona/{idPersona:\\d+}")
    public Map<String, Object> dePersona(@PathVariable Long idPersona) {
        return resguardoService.dePersona(idPersona);
    }

    // Firma en pantalla { firmaResguardante, firmaResponsable } o { papel: true } si se firmó en papel
    @PostMapping("/{idDocumento:\\d+}/firmar")
    public Map<String, Object> firmar(@PathVariable Long idDocumento, @RequestBody Map<String, Object> datos) {
        return resguardoService.firmar(idDocumento, datos);
    }
}
