package com.dozzer.controller;

import com.dozzer.service.impl.DocumentoFormatoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

// Formatos de Alta/Baja guardados (el PDF se arma en el navegador con estos datos)
@RestController
@RequestMapping("/api/documentos")
@PreAuthorize("isAuthenticated()")
public class DocumentoController {

    @Autowired
    private DocumentoFormatoService documentoFormatoService;

    // Cada quien ve solo lo que le corresponde
    @GetMapping
    public List<Map<String, Object>> listar(@RequestParam(required = false) String tipo,
                                            @RequestParam(required = false) Long idSolicitud,
                                            @RequestParam(required = false) Long idBien) {
        return documentoFormatoService.listar(tipo, idSolicitud, idBien);
    }

    @GetMapping("/conteo")
    public Map<String, Object> conteo() {
        return documentoFormatoService.conteo();
    }

    @GetMapping("/{idDocumento:\\d+}")
    public Map<String, Object> obtener(@PathVariable Long idDocumento) {
        return documentoFormatoService.obtener(idDocumento);
    }

    // Elimina un formato de alta/baja, un acta de inventario o una transferencia (solo administrador)
    @DeleteMapping("/{idDocumento:\\d+}")
    @PreAuthorize("hasRole('ADMIN')")
    public void eliminar(@PathVariable Long idDocumento) {
        documentoFormatoService.eliminar(idDocumento);
    }

    // Firmas dibujadas en el celular para el formato de alta o baja (Solicitó, Autorizó, Validó)
    @PostMapping("/{idDocumento:\\d+}/firmas")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> firmar(@PathVariable Long idDocumento, @RequestBody Map<String, Object> datos) {
        return documentoFormatoService.firmarFormato(idDocumento, datos);
    }

    // Cierra el formato abierto de alta o baja: recibe su folio y queda listo para firmar
    @PostMapping("/{idDocumento:\\d+}/cerrar")
    @PreAuthorize("hasRole('ADMIN') or hasAuthority('SOLICITUDES_AUTORIZAR')")
    public Map<String, Object> cerrar(@PathVariable Long idDocumento) {
        return documentoFormatoService.cerrarFormato(idDocumento);
    }
}
