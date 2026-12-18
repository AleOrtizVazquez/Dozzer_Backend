package com.dozzer.service.impl;

import com.dozzer.entity.*;
import com.dozzer.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

// Resguardo vehicular: igual que el resguardo individual de bienes, pero con los vehículos de los que
// cada persona es titular. Un préstamo no cambia el resguardo (el titular sigue siendo el original).
// Si cambian sus vehículos, se genera uno nuevo pendiente de firma y el anterior queda como HISTORICO.
// Firman: el resguardante, el Jefe de Recursos Materiales y quien lo registra en DOZZER.
@Service
public class ResguardoVehicularService {

    private static final Logger log = LoggerFactory.getLogger(ResguardoVehicularService.class);
    public static final String TIPO = "RESGUARDO_VEHICULAR";
    private static final DateTimeFormatter DMY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PersonaRepository personaRepository;
    @Autowired private DocumentoRepository documentoRepository;
    @Autowired private UsuarioRepository usuarioRepository;
    @Autowired private DocumentoFormatoService documentoFormatoService;

    // ===================== Pestaña "Resguardo vehicular" =====================

    @Transactional
    public List<Map<String, Object>> listar(Long idSede) {
        Usuario u = usuarioSesion();
        Map<Long, List<Map<String, Object>>> porPersona = vehiculosPorTitular();
        sincronizarExistentes(porPersona, u);
        Map<Long, Documento> vigentes = vigentes();
        Map<Long, Persona> personas = personaRepository.findAllById(porPersona.keySet()).stream()
                .collect(Collectors.toMap(Persona::getIdPersona, p -> p));
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map.Entry<Long, List<Map<String, Object>>> e : porPersona.entrySet()) {
            List<Map<String, Object>> vs = e.getValue();
            Object[] sede = sedePrincipal(vs);
            Long idSedeP = (Long) sede[0];
            if (idSede != null && !idSede.equals(idSedeP)) continue;
            Persona p = personas.get(e.getKey());
            Documento doc = vigentes.get(e.getKey());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("idPersona", e.getKey());
            m.put("nombre", p != null ? texto(p.getNombreCompleto()) : texto(vs.get(0).get("responsable_nombre")));
            m.put("numeroEmpleado", p != null ? texto(p.getNumeroEmpleado()) : "");
            m.put("idSede", idSedeP);
            m.put("sede", sede[1]);
            m.put("totalBienes", vs.size());
            m.put("estado", estado(doc, ids(vs)));
            m.put("idDocumento", doc != null ? doc.getIdDocumento() : null);
            r.add(m);
        }
        r.sort(Comparator.comparing(m -> String.valueOf(m.get("nombre")), String.CASE_INSENSITIVE_ORDER));
        return r;
    }

    @Transactional
    public Map<String, Object> dePersona(Long idPersona) {
        Usuario u = usuarioSesion();
        Documento doc = sincronizarPersona(idPersona, vehiculosPorTitular().getOrDefault(idPersona, List.of()), u);
        if (doc == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Esta persona no tiene vehículos a su cargo");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("idDocumento", doc.getIdDocumento());
        r.put("estado", doc.getEstado());
        r.put("estadoFirma", doc.getDatos() != null && doc.getDatos().get("firma") != null ? "FIRMADO" : "PENDIENTE");
        r.put("datos", doc.getDatos());
        return r;
    }

    // { firmaResguardante, firmaRecursos, firmaResponsable } o { papel: true }
    @Transactional
    public Map<String, Object> firmar(Long idDocumento, Map<String, Object> datos) {
        Usuario u = usuarioSesion();
        if (u == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sesión no válida");
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Resguardo no encontrado"));
        if (!TIPO.equals(doc.getTipo())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No es un resguardo vehicular");
        if (!"VIGENTE".equals(doc.getEstado())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Este resguardo ya fue reemplazado por uno más reciente; vuelve a abrirlo");
        }
        Map<String, Object> firma = new LinkedHashMap<>();
        firma.put("conforme", true);
        if (Boolean.TRUE.equals(datos.get("papel"))) {
            firma.put("papel", true);
        } else {
            firma.put("resguardante", firmaValida(datos.get("firmaResguardante"), "Falta la firma del responsable del vehículo"));
            firma.put("recursos", firmaValida(datos.get("firmaRecursos"), "Falta la firma del Jefe de Recursos Materiales"));
            firma.put("responsable", firmaValida(datos.get("firmaResponsable"), "Falta la firma de quien lo registra"));
        }
        firma.put("responsableNombre", nombre(u));
        firma.put("fecha", LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")));
        Map<String, Object> d = new LinkedHashMap<>(doc.getDatos() == null ? Map.of() : doc.getDatos());
        d.put("firma", firma);
        d.remove("requiereNuevaFirma");
        d.remove("pendienteFirma");
        doc.setDatos(d);
        documentoRepository.save(doc);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("success", true);
        r.put("idDocumento", doc.getIdDocumento());
        r.put("datos", d);
        return r;
    }

    // ===================== Actualización automática =====================

    // Cada 10 minutos: si a alguien con resguardo le cambiaron sus vehículos, se le genera uno nuevo
    @Scheduled(fixedDelay = 600_000, initialDelay = 120_000)
    @Transactional
    public void revisar() {
        try {
            sincronizarExistentes(vehiculosPorTitular(), null);
        } catch (Exception e) {
            log.warn("No se pudieron revisar los resguardos vehiculares", e);
        }
    }

    // Solo quien ya tiene resguardo: los demás se generan al abrirlo en la pestaña
    private void sincronizarExistentes(Map<Long, List<Map<String, Object>>> porPersona, Usuario u) {
        for (Long idPersona : vigentes().keySet()) {
            sincronizarPersona(idPersona, porPersona.getOrDefault(idPersona, List.of()), u);
        }
    }

    private Documento sincronizarPersona(Long idPersona, List<Map<String, Object>> vs, Usuario u) {
        List<Documento> vig = new ArrayList<>(documentoRepository.findByTipoAndIdPersonaAndEstado(TIPO, idPersona, "VIGENTE"));
        vig.sort(Comparator.comparing(Documento::getIdDocumento).reversed());
        Documento actual = vig.isEmpty() ? null : vig.get(0);
        for (int i = 1; i < vig.size(); i++) { vig.get(i).setEstado("HISTORICO"); documentoRepository.save(vig.get(i)); }
        if (vs.isEmpty()) {
            if (actual != null) { actual.setEstado("HISTORICO"); documentoRepository.save(actual); }
            return null;
        }
        List<Long> nuevos = ids(vs);
        List<Long> previos = actual != null ? idsDe(actual) : List.of();
        if (actual != null && previos.equals(nuevos)) return actual;

        Persona persona = personaRepository.findById(idPersona).orElse(null);
        if (persona == null) return actual;
        Object[] sede = sedePrincipal(vs);
        Map<String, Object> datos = construir(persona, (String) sede[1], vs);
        if (actual != null) {
            Set<Long> antes = new HashSet<>(previos), ahora = new HashSet<>(nuevos);
            datos.put("agregados", vs.stream().filter(v -> !antes.contains(num(v.get("id_vehiculo")))).map(v -> texto(v.get("placas"))).toList());
            List<String> retirados = new ArrayList<>();
            if (actual.getDatos() != null && actual.getDatos().get("filas") instanceof List<?> fs) {
                for (Object o : fs) if (o instanceof Map<?, ?> f && !ahora.contains(num(f.get("idVehiculo")))) retirados.add(texto(f.get("placas")));
            }
            datos.put("retirados", retirados);
            if (actual.getDatos() != null && actual.getDatos().get("firma") != null) datos.put("requiereNuevaFirma", true);
            datos.put("folioAnterior", actual.getFolio());
        }
        Documento nuevo = documentoFormatoService.registrarDocumentoInventario(TIPO, (Long) sede[0], null, idPersona, datos, u,
                LocalDateTime.now().getYear(), "VIGENTE");
        if (actual != null) { actual.setEstado("HISTORICO"); documentoRepository.save(actual); }
        return nuevo;
    }

    private Map<String, Object> construir(Persona p, String sede, List<Map<String, Object>> vs) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tipo", TIPO);
        d.put("folio", "");
        d.put("titulo", "RESGUARDO VEHICULAR DOZZER · " + texto(p.getNombreCompleto()));
        d.put("sede", sede);
        d.put("fecha", LocalDateTime.now().format(DMY));
        Map<String, Object> persona = new LinkedHashMap<>();
        persona.put("nombre", texto(p.getNombreCompleto()));
        persona.put("numeroEmpleado", texto(p.getNumeroEmpleado()));
        persona.put("puesto", p.getPuesto() != null ? texto(p.getPuesto().getNombrePuesto()) : "");
        persona.put("area", p.getPuesto() != null && p.getPuesto().getDepartamento() != null
                ? texto(p.getPuesto().getDepartamento().getNombreDepartamento()) : "");
        d.put("persona", persona);
        List<Map<String, Object>> filas = new ArrayList<>();
        for (Map<String, Object> v : vs) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("idVehiculo", num(v.get("id_vehiculo")));
            f.put("vehiculo", unir(" ", texto(v.get("marca")), texto(v.get("modelo"))));
            f.put("anio", v.get("anio") != null ? String.valueOf(v.get("anio")) : "");
            f.put("color", texto(v.get("color")));
            f.put("placas", texto(v.get("placas")));
            f.put("numeroSerie", texto(v.get("numero_serie")));
            f.put("tarjeta", texto(v.get("tarjeta_circulacion")));
            f.put("numeroEconomico", texto(v.get("numero_economico")));
            f.put("poliza", texto(v.get("poliza_numero")));
            f.put("aseguradora", texto(v.get("aseguradora")));
            f.put("vigencia", fecha(v.get("poliza_vigencia")));
            f.put("km", v.get("km_actual"));
            f.put("sede", texto(v.get("sede_nombre")));
            filas.add(f);
        }
        d.put("filas", filas);
        d.put("totalBienes", filas.size());
        d.put("pendienteFirma", true);
        d.put("recursosNombre", DocumentoFormatoService.VALIDO_NOMBRE);
        d.put("recursosCargo", DocumentoFormatoService.VALIDO_CARGO);
        d.put("idPersonaRecursos", idPersonaRecursos());
        return d;
    }

    // ===================== Utilidades =====================

    // Vehículos activos por titular. Si está prestado, el titular es quien lo prestó.
    private Map<Long, List<Map<String, Object>>> vehiculosPorTitular() {
        List<Map<String, Object>> filas = jdbc.queryForList(
                "select v.*, coalesce((select a.id_persona_anterior from vehiculo_asignaciones a where a.id_vehiculo = v.id_vehiculo " +
                "and a.estado = 'ACTIVA' and a.id_persona_anterior is not null order by a.id_asignacion desc limit 1), v.id_persona_responsable) as titular " +
                "from vehiculos v where v.activo order by v.placas");
        Map<Long, List<Map<String, Object>>> r = new LinkedHashMap<>();
        for (Map<String, Object> v : filas) {
            Long t = num(v.get("titular"));
            if (t != null) r.computeIfAbsent(t, k -> new ArrayList<>()).add(v);
        }
        return r;
    }

    private Map<Long, Documento> vigentes() {
        Map<Long, Documento> m = new HashMap<>();
        for (Documento d : documentoRepository.findByTipoAndEstado(TIPO, "VIGENTE")) {
            if (d.getIdPersona() != null) m.merge(d.getIdPersona(), d, (a, b) -> a.getIdDocumento() > b.getIdDocumento() ? a : b);
        }
        return m;
    }

    private String estado(Documento doc, List<Long> actuales) {
        if (doc == null) return "SIN_GENERAR";
        if (!idsDe(doc).equals(actuales)) return "DESACTUALIZADO";
        return doc.getDatos() != null && doc.getDatos().get("firma") != null ? "FIRMADO" : "PENDIENTE";
    }

    private static List<Long> ids(List<Map<String, Object>> vs) {
        return vs.stream().map(v -> num(v.get("id_vehiculo"))).filter(Objects::nonNull).sorted().toList();
    }

    private static List<Long> idsDe(Documento doc) {
        if (doc.getDatos() == null || !(doc.getDatos().get("filas") instanceof List<?> fs)) return List.of();
        return fs.stream().filter(o -> o instanceof Map).map(o -> num(((Map<?, ?>) o).get("idVehiculo")))
                .filter(Objects::nonNull).sorted().toList();
    }

    // [idSede, nombre] de la sede con más vehículos de la persona
    private static Object[] sedePrincipal(List<Map<String, Object>> vs) {
        Map<String, Integer> cuenta = new HashMap<>();
        Map<String, Long> idDe = new HashMap<>();
        for (Map<String, Object> v : vs) {
            String s = texto(v.get("sede_nombre"));
            if (s.isEmpty()) continue;
            cuenta.merge(s, 1, Integer::sum);
            idDe.putIfAbsent(s, num(v.get("id_sede")));
        }
        return cuenta.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(e -> new Object[]{idDe.get(e.getKey()), e.getKey()}).orElse(new Object[]{null, ""});
    }

    private Long idPersonaRecursos() {
        String buscado = normal(DocumentoFormatoService.VALIDO_NOMBRE);
        return personaRepository.findByEstatusTrue().stream()
                .filter(p -> normal(p.getNombreCompleto()).equals(buscado)).map(Persona::getIdPersona).findFirst().orElse(null);
    }

    private Usuario usuarioSesion() {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null) return null;
            return usuarioRepository.findByCorreoIgnoreCase(auth.getName()).orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nombre(Usuario u) {
        if (u.getPersona() != null && u.getPersona().getNombreCompleto() != null) return u.getPersona().getNombreCompleto();
        return u.getCorreo();
    }

    private static String firmaValida(Object v, String mensaje) {
        String s = v == null ? "" : String.valueOf(v);
        if (s.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, mensaje);
        if (!s.startsWith("data:image/png;base64,") || s.length() > 200_000 || !s.substring(22).matches("[A-Za-z0-9+/=]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La firma no es válida; vuelve a firmar");
        }
        return s;
    }

    private static String fecha(Object o) {
        if (o instanceof Date d) return d.toLocalDate().format(DMY);
        if (o instanceof LocalDate d) return d.format(DMY);
        return o == null ? "" : String.valueOf(o);
    }

    private static Long num(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try { return Long.valueOf(String.valueOf(o)); } catch (NumberFormatException e) { return null; }
    }

    private static String normal(String s) {
        return java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase().replaceAll("\\s+", " ").trim();
    }

    private static String texto(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String unir(String sep, String... partes) {
        return Arrays.stream(partes).filter(x -> x != null && !x.isBlank()).collect(Collectors.joining(sep));
    }
}
