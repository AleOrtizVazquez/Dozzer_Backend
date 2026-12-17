package com.dozzer.service.impl;

import com.dozzer.entity.*;
import com.dozzer.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

// Resguardo individual (formato FA-04-02-02) fuera del levantamiento de inventario.
// Cada persona tiene un resguardo VIGENTE con los bienes que tiene a su cargo (usuario directo).
// Cuando cambian sus bienes (alta, baja, transferencia, cambio de usuario), se genera uno nuevo
// "pendiente de firma" y el anterior queda como HISTORICO.
@Service
public class ResguardoService {

    private static final Logger log = LoggerFactory.getLogger(ResguardoService.class);
    private static final String TIPO = "RESGUARDO";

    @Autowired private BienRepository bienRepository;
    @Autowired private PersonaRepository personaRepository;
    @Autowired private DocumentoRepository documentoRepository;
    @Autowired private UsuarioRepository usuarioRepository;
    @Autowired private DocumentoFormatoService documentoFormatoService;

    // ===================== Pestaña "Resguardo individual" =====================

    // Personas con bienes a su cargo, con el estado de su resguardo. idSede: solo las de esa sede.
    @Transactional(readOnly = true)
    public List<Map<String, Object>> listar(Long idSede) {
        Usuario u = usuarioActual();
        Set<Long> permitidas = sedesPermitidas(u);
        Map<Long, List<Bien>> porPersona = new HashMap<>();
        for (Bien b : bienRepository.findByActivoTrueOrderByIdBienDesc()) {
            if (b.getUsuarioDirecto() == null) continue;
            porPersona.computeIfAbsent(b.getUsuarioDirecto().getIdPersona(), k -> new ArrayList<>()).add(b);
        }
        Map<Long, Documento> vigentes = new HashMap<>();
        for (Documento d : documentoRepository.findByTipoAndEstado(TIPO, "VIGENTE")) {
            if (d.getIdPersona() == null) continue;
            vigentes.merge(d.getIdPersona(), d, (a, b) -> a.getIdDocumento() > b.getIdDocumento() ? a : b);
        }
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map.Entry<Long, List<Bien>> e : porPersona.entrySet()) {
            List<Bien> bienes = e.getValue();
            Sede sede = sedePrincipal(bienes);
            Long idSedeP = sede != null ? sede.getIdSede() : null;
            if (idSede != null && !idSede.equals(idSedeP)) continue;
            if (permitidas != null && (idSedeP == null || !permitidas.contains(idSedeP))) continue;
            Persona p = bienes.get(0).getUsuarioDirecto();
            Documento doc = vigentes.get(e.getKey());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("idPersona", e.getKey());
            m.put("nombre", texto(p.getNombreCompleto()));
            m.put("numeroEmpleado", texto(p.getNumeroEmpleado()));
            m.put("idSede", idSedeP);
            m.put("sede", sede != null ? texto(sede.getNombreSede()) : "");
            m.put("totalBienes", bienes.size());
            m.put("estado", estado(doc, claves(bienes)));
            m.put("idDocumento", doc != null ? doc.getIdDocumento() : null);
            m.put("folio", doc != null ? doc.getFolio() : null);
            r.add(m);
        }
        r.sort(Comparator.comparing(m -> String.valueOf(m.get("nombre")), String.CASE_INSENSITIVE_ORDER));
        return r;
    }

    // Resguardo de una persona: se pone al día (si sus bienes cambiaron, se genera uno nuevo) y se devuelve
    @Transactional
    public Map<String, Object> dePersona(Long idPersona) {
        Usuario u = usuarioActual();
        List<Bien> bienes = bienRepository.findByActivoTrueAndUsuarioDirecto_IdPersona(idPersona);
        Set<Long> permitidas = sedesPermitidas(u);
        if (permitidas != null) {
            Sede s = sedePrincipal(bienes);
            if (s == null || !permitidas.contains(s.getIdSede())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Esta persona no es de tu sede");
            }
        }
        Documento doc = sincronizarPersona(idPersona, u);
        if (doc == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Esta persona no tiene bienes a su cargo");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("idDocumento", doc.getIdDocumento());
        r.put("estado", doc.getEstado());
        r.put("estadoFirma", estado(doc, claves(bienes)));
        r.put("datos", doc.getDatos());
        return r;
    }

    // Firma del resguardo vigente: en pantalla (resguardante y responsable) o "ya se firmó en papel"
    @Transactional
    public Map<String, Object> firmar(Long idDocumento, Map<String, Object> datos) {
        Usuario u = usuarioActual();
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Resguardo no encontrado"));
        if (!TIPO.equals(doc.getTipo())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No es un resguardo");
        if (!"VIGENTE".equals(doc.getEstado())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Este resguardo ya fue reemplazado por uno más reciente; vuelve a abrirlo");
        }
        Set<Long> permitidas = sedesPermitidas(u);
        if (permitidas != null && (doc.getIdSede() == null || !permitidas.contains(doc.getIdSede()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Este resguardo no es de tu sede");
        }
        boolean papel = Boolean.TRUE.equals(datos.get("papel"));
        Map<String, Object> firma = new LinkedHashMap<>();
        firma.put("conforme", true);
        firma.put("observaciones", "");
        if (papel) {
            firma.put("papel", true);
        } else {
            firma.put("resguardante", firmaValida(datos.get("firmaResguardante"), "Falta la firma de la persona"));
            firma.put("responsable", firmaValida(datos.get("firmaResponsable"), "Falta la firma del responsable"));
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

    // Lo llama ResguardoBienListener después de guardar cambios en bienes (en su propia transacción)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void sincronizar(Collection<Long> personas) {
        Usuario u = usuarioSesion();
        for (Long idPersona : personas) {
            if (idPersona == null) continue;
            // Solo se actualiza a quien ya tiene un resguardo: los demás se generan al abrirlos en la pestaña
            if (documentoRepository.findByTipoAndIdPersonaAndEstado(TIPO, idPersona, "VIGENTE").isEmpty()) continue;
            sincronizarPersona(idPersona, u);
        }
    }

    // Compara los bienes actuales con el resguardo vigente; si cambiaron, genera uno nuevo pendiente de firma.
    // Devuelve el resguardo vigente (null si la persona ya no tiene bienes).
    private Documento sincronizarPersona(Long idPersona, Usuario u) {
        List<Documento> vig = new ArrayList<>(documentoRepository.findByTipoAndIdPersonaAndEstado(TIPO, idPersona, "VIGENTE"));
        vig.sort(Comparator.comparing(Documento::getIdDocumento).reversed());
        Documento actual = vig.isEmpty() ? null : vig.get(0);
        // Si por alguna razón quedaron dos vigentes, el más reciente manda
        for (int i = 1; i < vig.size(); i++) { vig.get(i).setEstado("HISTORICO"); documentoRepository.save(vig.get(i)); }

        List<Bien> bienes = bienRepository.findByActivoTrueAndUsuarioDirecto_IdPersona(idPersona);
        List<String> nuevas = claves(bienes);
        if (bienes.isEmpty()) {
            // Ya no tiene nada a su cargo: su último resguardo queda como historial
            if (actual != null) { actual.setEstado("HISTORICO"); documentoRepository.save(actual); }
            return null;
        }
        List<String> previas = actual != null ? clavesDe(actual) : List.of();
        if (actual != null && previas.equals(nuevas)) return actual;

        Persona persona = personaRepository.findById(idPersona).orElse(null);
        if (persona == null) return actual;
        Sede sede = sedePrincipal(bienes);
        if (sede == null && persona.getSede() != null) sede = persona.getSede();
        Map<String, Object> datos = construir(persona, sede, bienes, actual);
        if (actual != null) {
            Set<String> antes = new HashSet<>(previas), ahora = new HashSet<>(nuevas);
            datos.put("agregados", nuevas.stream().filter(c -> !antes.contains(c)).toList());
            datos.put("retirados", previas.stream().filter(c -> !ahora.contains(c)).toList());
            Map<String, Object> previo = actual.getDatos() == null ? Map.of() : actual.getDatos();
            if (previo.get("firma") != null) datos.put("requiereNuevaFirma", true);
            datos.put("folioAnterior", actual.getFolio());
        }
        Documento nuevo = documentoFormatoService.registrarDocumentoInventario(TIPO, sede != null ? sede.getIdSede() : null,
                null, idPersona, datos, u, LocalDateTime.now().getYear(), "VIGENTE");
        if (actual != null) { actual.setEstado("HISTORICO"); documentoRepository.save(actual); }
        return nuevo;
    }

    // Datos del formato FA-04-02-02, igual que el del levantamiento (así el PDF es el mismo)
    private Map<String, Object> construir(Persona p, Sede sede, List<Bien> bienes, Documento anterior) {
        // El estado de cada bien: el que se registró en el resguardo anterior; si es nuevo, el de su ficha
        Map<String, Object> estadoPrevio = new HashMap<>();
        if (anterior != null && anterior.getDatos() != null && anterior.getDatos().get("filas") instanceof List<?> fs) {
            for (Object o : fs) if (o instanceof Map<?, ?> f && f.get("clave") != null) estadoPrevio.put(String.valueOf(f.get("clave")), f.get("estado"));
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tipo", TIPO);
        d.put("folio", "");
        d.put("titulo", "Resguardo · " + texto(p.getNombreCompleto()));
        d.put("formato", "FA-04-02-02");
        d.put("revision", "2");
        d.put("sede", sede != null ? texto(sede.getNombreSede()) : "");
        d.put("fecha", LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy")));
        Map<String, Object> persona = new LinkedHashMap<>();
        persona.put("nombre", texto(p.getNombreCompleto()));
        persona.put("numeroEmpleado", texto(p.getNumeroEmpleado()));
        persona.put("puesto", p.getPuesto() != null ? texto(p.getPuesto().getNombrePuesto()) : "");
        persona.put("area", p.getPuesto() != null && p.getPuesto().getDepartamento() != null
                ? texto(p.getPuesto().getDepartamento().getNombreDepartamento()) : "");
        d.put("persona", persona);
        List<Map<String, Object>> filas = new ArrayList<>();
        bienes.stream().sorted(Comparator.comparing(b -> texto(b.getClave()), String.CASE_INSENSITIVE_ORDER)).forEach(b -> {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("idBien", b.getIdBien());
            f.put("nombre", texto(b.getArticulo()));
            f.put("descripcion", unir(" · ", b.getCaracteristicas(), b.getMarca() != null ? b.getMarca().getNombreMarca() : null));
            f.put("clave", texto(b.getClave()));
            String ms = unir(" / ", b.getModelo(), b.getNumeroSerie());
            f.put("modeloSerie", ms.isBlank() ? "SIN MODELO" : ms);
            f.put("area", b.getUbicacion() != null ? texto(b.getUbicacion().getNombreArea()) : "");
            f.put("piezas", b.getCantidadPiezas() != null ? b.getCantidadPiezas() : 1);
            Object prev = estadoPrevio.get(texto(b.getClave()));
            f.put("estado", prev != null && !String.valueOf(prev).isBlank() ? prev : texto(b.getEstadoFisico()));
            filas.add(f);
        });
        d.put("filas", filas);
        d.put("totalBienes", filas.size());
        d.put("pendienteFirma", true);
        d.put("recursosNombre", DocumentoFormatoService.VALIDO_NOMBRE);
        d.put("recursosCargo", DocumentoFormatoService.VALIDO_CARGO);
        return d;
    }

    // ===================== Utilidades =====================

    // FIRMADO, PENDIENTE (falta firmar el vigente), SIN_GENERAR (aún no tiene) o DESACTUALIZADO (sus bienes cambiaron)
    private String estado(Documento doc, List<String> clavesActuales) {
        if (doc == null) return "SIN_GENERAR";
        if (!clavesDe(doc).equals(clavesActuales)) return "DESACTUALIZADO";
        return doc.getDatos() != null && doc.getDatos().get("firma") != null ? "FIRMADO" : "PENDIENTE";
    }

    private static List<String> claves(List<Bien> bienes) {
        return bienes.stream().map(b -> texto(b.getClave())).sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private static List<String> clavesDe(Documento doc) {
        if (doc.getDatos() == null || !(doc.getDatos().get("filas") instanceof List<?> fs)) return List.of();
        return fs.stream().filter(o -> o instanceof Map).map(o -> texto(((Map<?, ?>) o).get("clave")))
                .sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    // La sede donde está la mayoría de sus bienes
    private static Sede sedePrincipal(List<Bien> bienes) {
        Map<Long, Integer> cuenta = new HashMap<>();
        Map<Long, Sede> sedes = new HashMap<>();
        for (Bien b : bienes) {
            if (b.getUbicacion() == null || b.getUbicacion().getSede() == null) continue;
            Sede s = b.getUbicacion().getSede();
            cuenta.merge(s.getIdSede(), 1, Integer::sum);
            sedes.put(s.getIdSede(), s);
        }
        return cuenta.entrySet().stream().max(Map.Entry.comparingByValue()).map(e -> sedes.get(e.getKey())).orElse(null);
    }

    // null = todas; administrador con sedes asignadas o revisor = solo sus sedes
    private Set<Long> sedesPermitidas(Usuario u) {
        boolean admin = u.getRoles().stream().anyMatch(r -> "ADMIN".equalsIgnoreCase(r.getNombre()));
        Set<Long> sedes = u.getSedes().stream().map(Sede::getIdSede).collect(Collectors.toSet());
        if (admin && sedes.isEmpty()) return null;
        return sedes;
    }

    private Usuario usuarioActual() {
        Usuario u = usuarioSesion();
        if (u == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sesión no válida");
        return u;
    }

    private Usuario usuarioSesion() {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth == null) return null;
            return usuarioRepository.findByCorreoIgnoreCase(auth.getName()).orElse(null);
        } catch (Exception e) {
            log.debug("Sin usuario en sesión para el resguardo", e);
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

    private static String texto(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String unir(String sep, String... partes) {
        return Arrays.stream(partes).filter(x -> x != null && !x.isBlank()).map(String::trim).collect(Collectors.joining(sep));
    }
}
