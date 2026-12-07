package com.dozzer.controller;

import com.dozzer.service.impl.CorreoService;
import com.dozzer.service.impl.RequisicionFirmanteService;
import com.dozzer.service.impl.RequisicionFlujoService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Quién participa en la validación de requisiciones (solo administradores)
@RestController
@RequestMapping("/api/requisiciones/config")
@PreAuthorize("hasRole('ADMIN')")
public class RequisicionConfigController {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private RequisicionFirmanteService firmantes;
    @Autowired private CorreoService correo;

    @GetMapping
    public Map<String, Object> ver() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("correoActivo", correo.activo());
        r.put("sedes", jdbc.queryForList("select id_sede, nombre_sede from cat_sedes where coalesce(estatus, true) order by nombre_sede"));
        r.put("usuarios", jdbc.queryForList("select u.id_usuario, coalesce(p.nombre_completo, u.correo) nombre, u.correo from usuarios u "
                + "left join cat_personas p on p.id_persona = u.id_persona where u.activo order by 2"));
        r.put("responsables", jdbc.queryForList("select r.id_responsable, r.funcion, r.id_sede, s.nombre_sede sede, coalesce(p.nombre_completo, u.correo) nombre "
                + "from requisicion_responsables r join usuarios u on u.id_usuario = r.id_usuario left join cat_personas p on p.id_persona = u.id_persona "
                + "left join cat_sedes s on s.id_sede = r.id_sede order by 5"));
        // Nunca salen la firma, el PIN ni el código
        r.put("firmantes", jdbc.queryForList("select f.id_firmante, f.nivel, f.nombre, f.cargo, f.correo, f.id_sede, s.nombre_sede sede, (f.pin_hash is not null) registrado, "
                + "(f.pin_intentos >= 5) bloqueado, (select count(*) from requisicion_llaves l where l.id_firmante = f.id_firmante) huellas "
                + "from requisicion_firmantes f left join cat_sedes s on s.id_sede = f.id_sede where f.activo order by f.nombre"));
        return r;
    }

    @PostMapping("/responsables")
    public Map<String, Object> agregarResponsable(@RequestBody Map<String, Object> d) {
        String funcion = String.valueOf(d.get("funcion"));
        Long usuario = numero(d.get("idUsuario")), sede = numero(d.get("idSede"));
        if (!RequisicionFlujoService.FUNCIONES.contains(funcion) || usuario == null) throw malo("Elige a la persona y su función");
        Integer ya = jdbc.queryForObject("select count(*) from requisicion_responsables where funcion = ? and id_usuario = ? and id_sede is not distinct from cast(? as bigint)",
                Integer.class, funcion, usuario, sede);
        if (ya == null || ya == 0) jdbc.update("insert into requisicion_responsables (funcion, id_sede, id_usuario) values (?, ?, ?)", funcion, sede, usuario);
        return ver();
    }

    @DeleteMapping("/responsables/{id}")
    public Map<String, Object> quitarResponsable(@PathVariable Long id) {
        jdbc.update("delete from requisicion_responsables where id_responsable = ?", id);
        return ver();
    }

    @PostMapping("/firmantes")
    public Map<String, Object> agregarFirmante(@RequestBody Map<String, Object> d) {
        String nivel = String.valueOf(d.get("nivel")), nombre = texto(d.get("nombre"), 180), correoF = texto(d.get("correo"), 180);
        if (!List.of("JEFE", "DIRECCION").contains(nivel)) throw malo("Elige si es jefe de proyecto o alta dirección");
        if (nombre.length() < 3) throw malo("Escribe el nombre");
        if (!correoF.isBlank() && !correoF.matches("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) throw malo("El correo no es válido");
        jdbc.update("insert into requisicion_firmantes (nivel, nombre, cargo, correo, id_sede) values (?, ?, ?, ?, ?)",
                nivel, nombre, texto(d.get("cargo"), 120), correoF, numero(d.get("idSede")));
        return ver();
    }

    // No se borra: sus firmas anteriores siguen en los formatos
    @DeleteMapping("/firmantes/{id}")
    public Map<String, Object> quitarFirmante(@PathVariable Long id) {
        jdbc.update("update requisicion_firmantes set activo = false where id_firmante = ?", id);
        jdbc.update("delete from requisicion_enlaces where id_firmante = ?", id);
        return ver();
    }

    // Código de activación (se muestra una sola vez) y enlace para registrarse
    @PostMapping("/firmantes/{id}/codigo")
    public Map<String, Object> codigo(@PathVariable Long id) {
        String codigo = firmantes.nuevoCodigo(id);
        return Map.of("codigo", codigo, "enlace", firmantes.crearEnlace(id, null));
    }

    private static Long numero(Object v) {
        try { return v == null || String.valueOf(v).isBlank() ? null : Long.valueOf(String.valueOf(v)); }
        catch (NumberFormatException e) { throw malo("Dato no válido"); }
    }

    private static String texto(Object v, int max) {
        String s = v == null ? "" : String.valueOf(v).replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static ResponseStatusException malo(String m) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, m); }
}
