
package com.dozzer.controller;

import com.dozzer.service.BienService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/bienes")
public class BienController {

 @Autowired
 private BienService bienService;

 // Consultar bienes
 @GetMapping
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CONSULTAR')")
 public List<Map<String, Object>> listarBienes() {
  return bienService.listarBienes();
 }

 // Consultar un bien
 @GetMapping("/{id}")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CONSULTAR')")
 public Map<String, Object> obtenerBien(@PathVariable Long id) {
  return bienService.obtenerBien(id);
 }

 // Crear bien
 @PostMapping
 @ResponseStatus(HttpStatus.CREATED)
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CREAR')")
 public Map<String, Object> crearBien(
         @RequestBody Map<String, Object> datos) {

  return bienService.crearBien(datos);
 }

 // Clave que le tocará a un bien nuevo en esa ubicación (solo para mostrarla; se asigna al guardar)
 @GetMapping("/siguiente-clave")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CREAR')")
 public Map<String, Object> siguienteClave(@RequestParam(required = false) Long idUbicacion) {
  return bienService.siguienteClave(idUbicacion);
 }

 // Mover / reasignar uno o varios bienes
 @PostMapping("/mover")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_MODIFICAR')")
 public Map<String, Object> moverBienes(@RequestBody Map<String, Object> datos) {
  return bienService.moverBienes(datos);
 }

 // Historial de movimientos de un bien
 @GetMapping("/{id}/movimientos")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CONSULTAR')")
 public List<Map<String, Object>> movimientos(@PathVariable Long id) {
  return bienService.movimientos(id);
 }

 // Modificar bien
 @PutMapping("/{id}")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_MODIFICAR')")
 public Map<String, Object> actualizarBien(
         @PathVariable Long id,
         @RequestBody Map<String, Object> datos) {

  return bienService.actualizarBien(id, datos);
 }

 // Foto para un alta nueva: se sube primero y su llave viaja con el registro (o con la solicitud)
 @PostMapping(value = "/fotos", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_CREAR')")
 public Map<String, Object> subirFotoAlta(@RequestParam MultipartFile foto) throws java.io.IOException {
  return bienService.subirFotoAlta(foto.getBytes(), foto.getContentType());
 }

 // Tomar o cambiar la foto de un bien existente (administrador)
 @PostMapping(value = "/{id}/foto", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
 @PreAuthorize("hasRole('ADMIN')")
 public Map<String, Object> cambiarFoto(@PathVariable Long id, @RequestParam MultipartFile foto) throws java.io.IOException {
  return bienService.cambiarFoto(id, foto.getBytes(), foto.getContentType());
 }

 // Dar de baja bien
 @DeleteMapping("/{id}")
 @PreAuthorize("hasRole('ADMIN') or hasAuthority('BIENES_ELIMINAR')")
 public Map<String, Object> eliminarBien(@PathVariable Long id,
                                         @RequestParam(required = false) String motivo,
                                         @RequestParam(required = false) String lote) {
  return bienService.eliminarBien(id, motivo, lote);
 }

 // Importar bienes desde Excel
 @PostMapping("/importar")
 @ResponseStatus(HttpStatus.OK)
 @PreAuthorize("hasRole('ADMIN')")
 public Map<String, Object> importarBienes(
         @RequestBody Map<String, Object> request) {

  Object filas = request.get("rows");

  if (!(filas instanceof List<?> lista)) {
   throw new IllegalArgumentException(
           "El archivo no contiene una lista de registros válida");
  }

  List<Map<String, Object>> registros = lista.stream()
          .filter(Map.class::isInstance)
          .map(fila -> (Map<String, Object>) fila)
          .toList();

  if (registros.size() != lista.size()) {
   throw new IllegalArgumentException(
           "Una o más filas del archivo tienen un formato inválido");
  }

  return bienService.importarBienes(registros);
 }
}
