package com.dozzer.service.impl;

import com.dozzer.entity.*;
import com.dozzer.repository.DocumentoRepository;
import com.dozzer.repository.UsuarioRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

// Registro de los formatos de Alta/Baja. Se guarda una copia congelada de los datos (≈2 KB);
// el navegador arma el PDF con ellos, así que siempre sale igual aunque el bien cambie después.
@Service
@Transactional
public class DocumentoFormatoService {

    // Fecha como en los formatos en papel: 15-06-2026
    private static final DateTimeFormatter FECHA_CORTA = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    // Valida todos los formatos de bienes (alta, baja, transferencia y resguardo)
    public static final String VALIDO_NOMBRE = "Juan Carlos Zuno Muñiz";
    public static final String VALIDO_CARGO = "Jefe de Recursos Materiales";

    // Quién autoriza las altas, bajas y transferencias en cada sede (nombre de la sede sin acentos, en mayúsculas).
    // Con dos personas se ponen ambas como opción: se apoyan y firma la que esté (la primera queda por omisión).
    private static final Map<String, List<String>> AUTORIZA_POR_SEDE = Map.of(
            "ESTADO DE MEXICO", List.of("Ana Karen Martínez Huerta"),
            "GUADALAJARA", List.of("Yajaira Areni Barba Salinas"),
            "QUERETARO", List.of("Vanessa Pérez Poot", "Berenice Pájaro Morales"),
            "CELAYA", List.of("Carla Daniela Castro Pulquero"),
            "RIBERA", List.of("Ximena Cornejo Rivera"),
            "SECRETARIA GTO", List.of(VALIDO_NOMBRE));

    @Autowired private DocumentoRepository documentoRepository;
    @Autowired private UsuarioRepository usuarioRepository;
    @Autowired private com.dozzer.repository.SedeRepository sedeRepository;
    @Autowired private com.dozzer.repository.BienRepository bienRepository;
    @Autowired private com.dozzer.repository.SolicitudBienRepository solicitudBienRepository;
    @Autowired private com.dozzer.repository.LevantamientoRepository levantamientoRepository;
    @Autowired private com.dozzer.repository.PersonaRepository personaRepository;
    // Para armar al momento el borrador del acta de cierre (se carga perezoso: evita el ciclo)
    @Autowired @org.springframework.context.annotation.Lazy private LevantamientoService levantamientoService;

    // ---------- Registro ----------

    public Documento registrar(String tipo, Bien bien, SolicitudBien solicitud,
                               Usuario solicitante, Usuario autorizo, String observacionesExtra) {
        return registrar(tipo, bien, solicitud, solicitante, autorizo, observacionesExtra, null);
    }

    // Alta / Baja: como en el formato en papel, una operación = un formato con uno o varios bienes.
    // Los bienes que se registran juntos traen el mismo "lote": el primero crea el formato con su folio
    // y los siguientes se agregan a ese mismo formato. Sin lote, el formato es de un solo bien.
    public Documento registrar(String tipo, Bien bien, SolicitudBien solicitud,
                               Usuario solicitante, Usuario autorizo, String observacionesExtra, String lote) {
        Sede sedeBien = bien.getUbicacion() != null ? bien.getUbicacion().getSede() : null;
        Long idSede = sedeBien != null ? sedeBien.getIdSede() : solicitud != null ? solicitud.getIdSede() : null;
        if (sedeBien == null && idSede != null) sedeBien = sedeRepository.findById(idSede).orElse(null);
        String lt = limpiarLote(lote);
        String sede = sedeBien != null ? texto(sedeBien.getNombreSede()) : "";

        Map<String, Object> fila = filaBien(bien);
        fila.put("idBien", bien.getIdBien());
        if (solicitud != null) fila.put("idSolicitud", solicitud.getIdSolicitud());

        List<String> obs = new ArrayList<>();
        if (solicitud != null && solicitud.getMotivoSolicitud() != null && !solicitud.getMotivoSolicitud().isBlank())
            obs.add(texto(bien.getClave()) + " · Motivo: " + solicitud.getMotivoSolicitud().trim());
        if (solicitud != null && solicitud.getMotivoResolucion() != null && !solicitud.getMotivoResolucion().isBlank())
            obs.add(texto(bien.getClave()) + " · Comentario del administrador: " + solicitud.getMotivoResolucion().trim());
        if (observacionesExtra != null && !observacionesExtra.isBlank()) obs.add(observacionesExtra.trim());

        Optional<Documento> abierto = lt == null ? Optional.empty() : formatoDelLote(tipo, idSede, lt);
        if (abierto.isPresent()) {
            Documento doc = abierto.get();
            Map<String, Object> d = new LinkedHashMap<>(doc.getDatos());
            List<Map<String, Object>> filas = filasDe(d);
            filas.removeIf(f -> bien.getIdBien() != null && bien.getIdBien().equals(numero(f.get("idBien"))));
            filas.add(fila);
            d.put("filas", filas);
            d.remove("detalle");   // la ficha del bien solo va cuando el formato es de uno solo
            List<String> previas = new ArrayList<>(Arrays.asList(texto((String) d.get("observaciones")).split("\n")));
            previas.removeIf(String::isBlank);
            for (String o : obs) if (!previas.contains(o)) previas.add(o);
            d.put("observaciones", limitar(String.join("\n", previas), 1500));
            Object autorizaPrevio = d.get("autorizo");
            if (solicitud != null && autorizo != null) { d.put("autorizo", nombre(autorizo)); d.put("autorizoCargo", cargo(autorizo)); doc.setIdUsuarioAutorizo(autorizo.getIdUsuario()); }
            if (tieneAutorizaDeSede(sedeBien)) { d.put("autorizo", autorizaPrevio); ponerAutorizaDeSede(d, sedeBien); }
            doc.setDatos(d);
            return documentoRepository.save(doc);
        }

        String folio = siguienteFolio(tipo, sedeBien);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tipo", tipo);
        d.put("folio", folio);
        if (lt != null) d.put("lote", lt);
        d.put("sede", sede);
        LocalDateTime fecha = solicitud != null && solicitud.getFechaSolicitud() != null
                ? solicitud.getFechaSolicitud() : LocalDateTime.now();
        d.put("fecha", fecha.format(FECHA_CORTA));
        d.put("filas", new ArrayList<>(List.of(fila)));

        List<Map<String, Object>> detalle = new ArrayList<>();
        detalle.add(campo("Clasificación", bien.getClasificacion() != null ? bien.getClasificacion().getNombre() : null));
        detalle.add(campo("Ubicación", unir(" · ", bien.getUbicacion() != null ? bien.getUbicacion().getNombreArea() : null, sede)));
        detalle.add(campo("Responsable", bien.getResponsableArea() != null ? bien.getResponsableArea().getNombreCompleto() : null));
        detalle.add(campo("Estado físico", bien.getEstadoFisico()));
        detalle.add(campo("Piezas", String.valueOf(bien.getCantidadPiezas() != null ? bien.getCantidadPiezas() : 1)));
        detalle.add(campo("Usuario directo", bien.getUsuarioDirecto() != null ? bien.getUsuarioDirecto().getNombreCompleto() : null));
        d.put("detalle", detalle);
        d.put("observaciones", String.join("\n", obs));
        // Captura directa (sin solicitud): quien captura no es quien solicita ni autoriza; esos nombres
        // se escriben después en Firmas o a mano en el papel. Validó sigue siendo el Jefe de Recursos Materiales.
        if (solicitud != null) ponerFirmantes(d, solicitante, autorizo);
        else ponerFirmantes(d, null, null);
        ponerAutorizaDeSede(d, sedeBien);

        // Correos sugeridos para compartir
        List<Map<String, Object>> contactos = new ArrayList<>();
        if (solicitud != null && solicitante != null) contactos.add(contacto(nombre(solicitante), solicitante.getCorreo(), "Solicitó"));
        if (bien.getResponsableArea() != null) contactos.add(contacto(bien.getResponsableArea().getNombreCompleto(), bien.getResponsableArea().getCorreo(), "Responsable"));
        if (bien.getUsuarioDirecto() != null) contactos.add(contacto(bien.getUsuarioDirecto().getNombreCompleto(), bien.getUsuarioDirecto().getCorreo(), "Usuario directo"));
        d.put("contactos", contactos.stream().filter(c -> c.get("correo") != null && !c.get("correo").toString().isBlank()).toList());
        if (solicitud != null && solicitante != null) d.put("correoSugerido", solicitante.getCorreo());

        Documento doc = new Documento();
        doc.setTipo(tipo);
        doc.setEstado("VIGENTE");
        doc.setFolio(folio);
        doc.setIdSede(idSede);
        doc.setIdUsuarioSolicitante(solicitante != null ? solicitante.getIdUsuario() : null);
        doc.setIdUsuarioAutorizo(autorizo != null ? autorizo.getIdUsuario() : null);
        doc.setIdSolicitud(solicitud != null ? solicitud.getIdSolicitud() : null);
        doc.setDatos(d);
        return documentoRepository.save(doc);
    }

    // ---------- Formatos anteriores (de prueba) ----------
    // Se ejecuta una sola vez: la migración 0043 marca los formatos de alta, baja y transferencia con "renumerar".
    // No se borra nada: se les da folio nuevo por sede (CE0001, CE0002…, en orden de fecha) y sus datos
    // se completan con lo que trae el formato nuevo (fecha corta, cargos, Validó, sede origen/destino).
    public int actualizarFormatosAnteriores() {
        List<Documento> marcados = new ArrayList<>();
        for (String tipo : List.of("ALTA", "BAJA", "TRANSFERENCIA"))
            for (Documento x : documentoRepository.findByTipoOrderByIdDocumentoDesc(tipo))
                if (x.getDatos() != null && Boolean.TRUE.equals(x.getDatos().get("renumerar"))) marcados.add(x);
        if (marcados.isEmpty()) return 0;
        // Folio temporal para no chocar con la regla de folio único mientras se renumera
        for (Documento x : marcados) x.setFolio("TMP-" + x.getIdDocumento());
        documentoRepository.saveAllAndFlush(marcados);

        marcados.sort(Comparator.comparing(Documento::getFechaCreacion, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Documento::getIdDocumento));
        Map<String, Integer> consecutivo = new HashMap<>();
        Map<Long, Sede> sedes = new HashMap<>();
        for (Documento x : marcados) {
            Sede sede = x.getIdSede() == null ? null : sedes.computeIfAbsent(x.getIdSede(), id -> sedeRepository.findById(id).orElse(null));
            String prefijo = sede != null && sede.getPrefijoClave() != null && !sede.getPrefijoClave().isBlank()
                    ? sede.getPrefijoClave().trim().toUpperCase(new Locale("es", "MX")) : "DZ";
            int n = consecutivo.merge(x.getTipo() + "|" + prefijo, 1, Integer::sum);
            String folio = prefijo + String.format("%04d", n);

            Map<String, Object> d = new LinkedHashMap<>(x.getDatos());
            d.remove("renumerar");
            d.put("folio", folio);
            if (sede != null && texto((String) d.get("sede")).isBlank()) d.put("sede", texto(sede.getNombreSede()));
            // Fecha como en el papel: 15-06-2026 (la de la solicitud si la hubo)
            SolicitudBien sol = x.getIdSolicitud() == null ? null : solicitudBienRepository.findById(x.getIdSolicitud()).orElse(null);
            LocalDateTime fecha = sol != null && sol.getFechaSolicitud() != null ? sol.getFechaSolicitud() : x.getFechaCreacion();
            if (fecha != null && !String.valueOf(d.get("fecha")).matches("\\d{2}-\\d{2}-\\d{4}")) d.put("fecha", fecha.format(FECHA_CORTA));
            // Renglón del bien con las columnas del formato en papel
            List<Map<String, Object>> filas = filasDe(d);
            if (!"TRANSFERENCIA".equals(x.getTipo()) && filas.size() <= 1 && x.getIdBien() != null) {
                Bien b = bienRepository.findById(x.getIdBien()).orElse(null);
                if (b != null) {
                    Map<String, Object> fila = filaBien(b);
                    fila.put("idBien", b.getIdBien());
                    if (x.getIdSolicitud() != null) fila.put("idSolicitud", x.getIdSolicitud());
                    if (!filas.isEmpty() && Boolean.TRUE.equals(filas.get(0).get("anulado"))) fila.put("anulado", true);
                    d.put("filas", new ArrayList<>(List.of(fila)));
                }
            }
            // Firmantes con cargo; Validó siempre el Jefe de Recursos Materiales
            Usuario sol2 = x.getIdUsuarioSolicitante() == null ? null : usuarioRepository.findById(x.getIdUsuarioSolicitante()).orElse(null);
            Usuario aut = x.getIdUsuarioAutorizo() == null ? null : usuarioRepository.findById(x.getIdUsuarioAutorizo()).orElse(null);
            if (texto((String) d.get("solicitoCargo")).isBlank()) d.put("solicitoCargo", cargo(sol2));
            if (texto((String) d.get("autorizoCargo")).isBlank()) d.put("autorizoCargo", cargo(aut));
            d.putIfAbsent("valido", VALIDO_NOMBRE);
            d.putIfAbsent("validoCargo", VALIDO_CARGO);
            if ("TRANSFERENCIA".equals(x.getTipo())) {
                d.putIfAbsent("sedeDestino", d.get("sede"));
                d.putIfAbsent("sedeOrigen", d.get("sede"));
            }
            if ("BORRADOR".equals(x.getEstado())) x.setEstado(filas.isEmpty() ? "ANULADO" : "VIGENTE");
            x.setFolio(folio);
            x.setDatos(d);
        }
        documentoRepository.saveAllAndFlush(marcados);
        return marcados.size();
    }

    // Formato de la misma operación (mismo tipo, sede y lote) que siga vigente
    private Optional<Documento> formatoDelLote(String tipo, Long idSede, String lote) {
        List<Documento> docs = idSede != null ? documentoRepository.findByTipoAndIdSede(tipo, idSede)
                : documentoRepository.findByTipoOrderByIdDocumentoDesc(tipo).stream().filter(x -> x.getIdSede() == null).toList();
        return docs.stream()
                .filter(x -> !"ANULADO".equals(x.getEstado()) && x.getDatos() != null && lote.equals(x.getDatos().get("lote"))
                        && !(x.getDatos().get("firmas") instanceof Map<?, ?> f && !f.isEmpty()))   // ya firmado: no se le agregan bienes
                .max(Comparator.comparing(Documento::getIdDocumento));
    }

    // El lote lo genera la pantalla; solo se aceptan letras, números y guiones
    public static String limpiarLote(Object lote) {
        if (lote == null) return null;
        String t = String.valueOf(lote).trim();
        return t.matches("[A-Za-z0-9-]{6,40}") ? t : null;
    }

    // Cerrar el formato abierto: recibe su folio (CE0001) y ya se puede firmar
    public Map<String, Object> cerrarFormato(Long idDocumento) {
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Documento no encontrado"));
        if (!puedeVer(doc)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes acceso a este documento");
        if (!"ALTA".equals(doc.getTipo()) && !"BAJA".equals(doc.getTipo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Solo los formatos de alta y baja se cierran");
        if (!"BORRADOR".equals(doc.getEstado())) throw new ResponseStatusException(HttpStatus.CONFLICT, "Este formato ya está cerrado");
        Map<String, Object> d = new LinkedHashMap<>(doc.getDatos());
        if (filasDe(d).isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "El formato no tiene bienes");
        Sede sede = null;
        if (doc.getIdSede() != null) sede = sedeRepository.findById(doc.getIdSede()).orElse(null);
        String folio = siguienteFolio(doc.getTipo(), sede);
        doc.setFolio(folio);
        doc.setEstado("VIGENTE");
        d.put("folio", folio);
        doc.setDatos(d);
        documentoRepository.save(doc);
        Map<String, Object> r = resumen(doc);
        r.put("datos", d);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filasDe(Map<String, Object> d) {
        List<Map<String, Object>> filas = new ArrayList<>();
        if (d.get("filas") instanceof List<?> l) for (Object o : l) if (o instanceof Map<?, ?> m) filas.add(new LinkedHashMap<>((Map<String, Object>) m));
        return filas;
    }

    private static Long numero(Object v) {
        if (v == null) return null;
        try { return Long.valueOf(String.valueOf(v)); } catch (NumberFormatException e) { return null; }
    }

    // ¿El formato incluye este bien o esta solicitud? (formatos de varios bienes)
    private static boolean incluye(Documento doc, String campo, Long valor) {
        if (valor == null || doc.getDatos() == null) return false;
        return filasDe(doc.getDatos()).stream().anyMatch(f -> valor.equals(numero(f.get(campo))));
    }

    // Transferencia: el bien (o varios) pasa a otra persona. Uno solo por movimiento, con todos los bienes.
    public Documento registrarTransferencia(List<Bien> bienes, List<MovimientoBienService.Foto> antes, String motivo,
                                            Usuario solicitante, Usuario autorizo, SolicitudBien solicitud) {
        if (bienes == null || bienes.isEmpty()) return null;
        Bien primero = bienes.get(0);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("tipo", "TRANSFERENCIA");
        d.put("folio", "");
        Sede sedeDestino = primero.getUbicacion() != null ? primero.getUbicacion().getSede() : null;
        String sede = sedeDestino != null ? texto(sedeDestino.getNombreSede()) : "";
        LocalDateTime fecha = solicitud != null && solicitud.getFechaSolicitud() != null
                ? solicitud.getFechaSolicitud() : LocalDateTime.now();
        d.put("fecha", fecha.format(FECHA_CORTA));

        List<Map<String, Object>> filas = new ArrayList<>();
        Set<String> entregan = new LinkedHashSet<>();
        Set<String> sedesOrigen = new LinkedHashSet<>();
        for (int i = 0; i < bienes.size(); i++) {
            Bien b = bienes.get(i);
            MovimientoBienService.Foto a = i < antes.size() ? antes.get(i) : null;
            Map<String, Object> fila = filaBien(b);
            String quien = a == null ? "" : (a.responsable() != null ? a.responsable() : a.usuario() != null ? a.usuario() : "Sin asignar");
            fila.put("origen", unir(" · ", a != null ? a.ubicacion() : null, quien));
            if (a != null && a.sede() != null && !a.sede().isBlank()) sedesOrigen.add(a.sede());
            filas.add(fila);
            entregan.add(quien);
        }
        d.put("filas", filas);
        // Como en el formato FA-04-02-05: sede origen y sede destino
        String sedeOrigen = sedesOrigen.isEmpty() ? sede : sedesOrigen.size() == 1 ? sedesOrigen.iterator().next() : "Varias (ver tabla)";
        d.put("sedeOrigen", sedeOrigen);
        d.put("sedeDestino", sede);
        d.put("sede", sede);

        String recibe = primero.getResponsableArea() != null ? primero.getResponsableArea().getNombreCompleto()
                : primero.getUsuarioDirecto() != null ? primero.getUsuarioDirecto().getNombreCompleto() : "";
        Map<String, Object> destino = new LinkedHashMap<>();
        destino.put("ubicacion", primero.getUbicacion() != null ? primero.getUbicacion().getNombreArea() : "");
        destino.put("sede", sede);
        destino.put("responsable", primero.getResponsableArea() != null ? primero.getResponsableArea().getNombreCompleto() : "");
        destino.put("usuario", primero.getUsuarioDirecto() != null ? primero.getUsuarioDirecto().getNombreCompleto() : "");
        d.put("destino", destino);
        entregan.remove("");
        d.put("entrega", entregan.size() == 1 ? entregan.iterator().next() : entregan.isEmpty() ? "" : "Varios (ver tabla)");
        d.put("recibe", recibe);

        List<String> obs = new ArrayList<>();
        if (motivo != null && !motivo.isBlank()) obs.add("Motivo: " + motivo.trim());
        if (solicitud != null && solicitud.getMotivoResolucion() != null && !solicitud.getMotivoResolucion().isBlank())
            obs.add("Comentario del administrador: " + solicitud.getMotivoResolucion().trim());
        d.put("observaciones", String.join("\n", obs));
        ponerFirmantes(d, solicitante, autorizo);
        ponerAutorizaDeSede(d, sedeDestino);

        Documento doc = new Documento();
        doc.setTipo("TRANSFERENCIA");
        doc.setEstado("VIGENTE");
        doc.setIdSede(primero.getUbicacion() != null && primero.getUbicacion().getSede() != null ? primero.getUbicacion().getSede().getIdSede()
                : solicitud != null ? solicitud.getIdSede() : null);
        doc.setIdBien(bienes.size() == 1 ? primero.getIdBien() : null);
        doc.setIdSolicitud(solicitud != null ? solicitud.getIdSolicitud() : null);
        doc.setIdUsuarioSolicitante(solicitante != null ? solicitante.getIdUsuario() : null);
        doc.setIdUsuarioAutorizo(autorizo != null ? autorizo.getIdUsuario() : null);
        doc.setDatos(d);
        documentoRepository.saveAndFlush(doc);
        String folio = siguienteFolio("TRANSFERENCIA", sedeDestino);
        doc.setFolio(folio);
        Map<String, Object> conFolio = new LinkedHashMap<>(d);
        conFolio.put("folio", folio);
        doc.setDatos(conFolio);
        return documentoRepository.save(doc);
    }

    // Actas del inventario anual (inicio y cierre): datos ya armados por el levantamiento
    public Documento registrarActa(String tipo, Long idSede, Map<String, Object> datos, Usuario usuario, int anio) {
        Object idLev = datos.get("idLevantamiento");
        Long idLevantamiento = idLev == null ? null : Long.valueOf(String.valueOf(idLev));
        return registrarDocumentoInventario(tipo, idSede, idLevantamiento, null, datos, usuario, anio, "VIGENTE");
    }

    // Actas y resguardos del inventario. Folio: AI- (acta de inicio), AC- (acta de cierre), R- (resguardo)
    public Documento registrarDocumentoInventario(String tipo, Long idSede, Long idLevantamiento, Long idPersona,
                                                  Map<String, Object> datos, Usuario usuario, int anio, String estado) {
        Documento doc = new Documento();
        doc.setTipo(tipo);
        doc.setEstado(estado);
        doc.setIdSede(idSede);
        doc.setIdLevantamiento(idLevantamiento);
        doc.setIdPersona(idPersona);
        doc.setIdUsuarioSolicitante(usuario != null ? usuario.getIdUsuario() : null);
        doc.setIdUsuarioAutorizo(usuario != null ? usuario.getIdUsuario() : null);
        doc.setDatos(datos);
        documentoRepository.saveAndFlush(doc);
        String prefijo = "ACTA_INICIO".equals(tipo) ? "AI" : "ACTA_CIERRE".equals(tipo) ? "AC" : "RESGUARDO_VEHICULAR".equals(tipo) ? "RV" : "R";
        String folio = prefijo + "-" + String.valueOf(anio).substring(2) + "-" + String.format("%04d", doc.getIdDocumento());
        doc.setFolio(folio);
        Map<String, Object> conFolio = new LinkedHashMap<>(datos);
        conFolio.put("folio", folio);
        doc.setDatos(conFolio);
        return documentoRepository.save(doc);
    }

    // Al revocar una autorización, su documento queda anulado (no se borra)
    // En un formato de varios bienes: si sigue abierto, el bien se quita; si ya se cerró, su renglón queda anulado
    // (y el formato completo, si ya no le queda ningún bien vigente).
    public void anularPorSolicitud(Long idSolicitud) {
        documentoRepository.findByIdSolicitud(idSolicitud).forEach(doc -> {
            doc.setEstado("ANULADO");
            documentoRepository.save(doc);
        });
        for (String tipo : List.of("ALTA", "BAJA")) {
            for (Documento doc : documentoRepository.findByTipoOrderByIdDocumentoDesc(tipo)) {
                if ("ANULADO".equals(doc.getEstado()) || !incluye(doc, "idSolicitud", idSolicitud)) continue;
                Map<String, Object> d = new LinkedHashMap<>(doc.getDatos());
                List<Map<String, Object>> filas = filasDe(d);
                if ("BORRADOR".equals(doc.getEstado())) {
                    filas.removeIf(f -> idSolicitud.equals(numero(f.get("idSolicitud"))));
                    if (filas.isEmpty()) { documentoRepository.delete(doc); continue; }
                } else {
                    filas.forEach(f -> { if (idSolicitud.equals(numero(f.get("idSolicitud")))) f.put("anulado", true); });
                    if (filas.stream().allMatch(f -> Boolean.TRUE.equals(f.get("anulado")))) doc.setEstado("ANULADO");
                }
                d.put("filas", filas);
                doc.setDatos(d);
                documentoRepository.save(doc);
            }
        }
    }

    // Tipos que el administrador puede eliminar desde la vista Documentos
    private static final Set<String> ELIMINABLES = Set.of("ALTA", "BAJA", "ACTA_INICIO", "ACTA_CIERRE", "TRANSFERENCIA");

    // Borra el documento definitivamente. Si es un acta, el levantamiento deja de apuntar a ella.
    public void eliminar(Long idDocumento) {
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Documento no encontrado"));
        if (!puedeVer(doc)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes acceso a este documento");
        if (!ELIMINABLES.contains(doc.getTipo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Este tipo de documento no se puede eliminar aquí");
        for (Levantamiento l : levantamientoRepository.findByIdDocumentoInicioOrIdDocumentoCierre(idDocumento, idDocumento)) {
            if (idDocumento.equals(l.getIdDocumentoInicio())) l.setIdDocumentoInicio(null);
            if (idDocumento.equals(l.getIdDocumentoCierre())) l.setIdDocumentoCierre(null);
            levantamientoRepository.save(l);
        }
        documentoRepository.delete(doc);
    }

    // ---------- Consulta con alcance ----------

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listar(String tipo, Long idSolicitud, Long idBien) {
        return visibles().stream()
                // Las requisiciones tienen su propia pestaña
                // Requisiciones: solo ya autorizadas (las que van en trámite se ven en su pestaña)
                .filter(doc -> !RequisicionService.TIPO.equals(doc.getTipo())
                        || requisicionAutorizada(doc))
                .filter(doc -> tipo == null || tipo.isBlank() || tipo.equalsIgnoreCase(doc.getTipo())
                        || ("ACTAS".equalsIgnoreCase(tipo) && doc.getTipo() != null && doc.getTipo().startsWith("ACTA")))
                .filter(doc -> idSolicitud == null || idSolicitud.equals(doc.getIdSolicitud()) || incluye(doc, "idSolicitud", idSolicitud))
                .filter(doc -> idBien == null || idBien.equals(doc.getIdBien()) || incluye(doc, "idBien", idBien))
                .map(this::resumen)
                .toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> conteo() {
        Map<String, Object> r = new LinkedHashMap<>();
        List<Documento> docs = visibles();
        r.put("ALTA", docs.stream().filter(d -> "ALTA".equals(d.getTipo())).count());
        r.put("BAJA", docs.stream().filter(d -> "BAJA".equals(d.getTipo())).count());
        r.put("ACTAS", docs.stream().filter(d -> d.getTipo() != null && d.getTipo().startsWith("ACTA")).count());
        r.put("RESGUARDO", docs.stream().filter(d -> "RESGUARDO".equals(d.getTipo())).count());
        r.put("RESGUARDO_VEHICULAR", docs.stream().filter(d -> "RESGUARDO_VEHICULAR".equals(d.getTipo())).count());
        r.put("TRANSFERENCIA", docs.stream().filter(d -> "TRANSFERENCIA".equals(d.getTipo())).count());
        r.put("REQUISICION", docs.stream().filter(d -> RequisicionService.TIPO.equals(d.getTipo())
                && requisicionAutorizada(d)).count());
        return r;
    }

    private static boolean requisicionAutorizada(Documento d) {
        return "AUTORIZADA".equals(d.getEstado()) || "APROBADA".equals(d.getEstado()) || RequisicionFlujoService.VALIDADAS.contains(d.getEstado());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> obtener(Long idDocumento) {
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Documento no encontrado"));
        if (!puedeVer(doc)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes acceso a este documento");
        Map<String, Object> r = resumen(doc);
        Map<String, Object> datos = doc.getDatos();
        // Acta de cierre en borrador: se arma con lo capturado hasta este momento
        if ("BORRADOR".equals(doc.getEstado()) && "ACTA_CIERRE".equals(doc.getTipo()) && doc.getIdLevantamiento() != null) {
            datos = new LinkedHashMap<>(levantamientoService.datosActaCierre(doc.getIdLevantamiento()));
            datos.put("folio", doc.getFolio());
        }
        r.put("datos", datos);
        return r;
    }

    private static final List<String> LUGARES_FIRMA = List.of("solicito", "autorizo", "valido");

    public Map<String, Object> firmarFormato(Long idDocumento, Map<String, Object> datos) {
        Documento doc = documentoRepository.findById(idDocumento)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Documento no encontrado"));
        if (!puedeVer(doc)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No tienes acceso a este documento");
        if (!"ALTA".equals(doc.getTipo()) && !"BAJA".equals(doc.getTipo()) && !"TRANSFERENCIA".equals(doc.getTipo()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Solo los formatos de alta y baja se firman aquí");
        if ("ANULADO".equals(doc.getEstado())) throw new ResponseStatusException(HttpStatus.CONFLICT, "El formato está anulado");
        if ("BORRADOR".equals(doc.getEstado()) && datos != null && datos.get("firmas") instanceof Map<?, ?> fm && !fm.isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Primero cierra el formato (asigna su folio) y después se firma");
        Map<String, Object> d = new LinkedHashMap<>(doc.getDatos() == null ? Map.of() : doc.getDatos());
        Map<String, Object> firmas = new LinkedHashMap<>();
        if (d.get("firmas") instanceof Map<?, ?> previas) previas.forEach((k, v) -> firmas.put(String.valueOf(k), v));
        Object nuevas = datos == null ? null : datos.get("firmas");
        if (nuevas instanceof Map<?, ?> m) {
            for (String lugar : LUGARES_FIRMA) {
                if (!m.containsKey(lugar)) continue;
                String f = firmaValida(m.get(lugar));
                if (f == null) firmas.remove(lugar); else firmas.put(lugar, f);
            }
        }
        d.put("firmas", firmas);
        // Nombre y cargo de quien solicitó / autorizó, y observaciones: los ajusta el administrador o el revisor
        Alcance a = alcance();
        if (a.todos() || !a.sedes().isEmpty()) {
            if (datos != null && datos.get("personas") instanceof Map<?, ?> ps) {
                for (String lugar : List.of("solicito", "autorizo")) {
                    if (!(ps.get(lugar) instanceof Map<?, ?> p)) continue;
                    if (p.containsKey("nombre")) d.put(lugar, limitar(p.get("nombre"), 120));
                    if (p.containsKey("cargo")) d.put(lugar + "Cargo", limitar(p.get("cargo"), 120));
                }
            }
            if (datos != null && datos.containsKey("observaciones")) d.put("observaciones", limitar(datos.get("observaciones"), 1500));
        }
        doc.setDatos(d);
        documentoRepository.save(doc);
        Map<String, Object> r = resumen(doc);
        r.put("datos", d);
        return r;
    }

    // Firma dibujada en pantalla: PNG en base64 de tamaño razonable (vacía = firma en papel)
    private static String firmaValida(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        if (s.isBlank()) return null;
        if (!s.startsWith("data:image/png;base64,") || s.length() > 200_000 || !s.substring(22).matches("[A-Za-z0-9+/=]+")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La firma no es válida; vuelve a dibujarla");
        }
        return s;
    }

    // Admin sin sede asignada: todos. Admin/revisor con sedes: solo esas sedes. Empleado: solo los suyos.
    private List<Documento> visibles() {
        Alcance a = alcance();
        if (a.todos) return documentoRepository.findAllByOrderByIdDocumentoDesc();
        if (!a.sedes.isEmpty()) return documentoRepository.findByIdSedeInOrderByIdDocumentoDesc(a.sedes);
        return documentoRepository.findByIdUsuarioSolicitanteOrIdPersonaOrderByIdDocumentoDesc(a.idUsuario, a.idPersona);
    }

    private boolean puedeVer(Documento doc) {
        Alcance a = alcance();
        if (a.todos) return true;
        if (!a.sedes.isEmpty()) return doc.getIdSede() != null && a.sedes.contains(doc.getIdSede());
        return a.idUsuario.equals(doc.getIdUsuarioSolicitante())
                || (doc.getIdPersona() != null && doc.getIdPersona().equals(a.idPersona));
    }

    // idPersona: la persona del empleado (para ver sus resguardos); -1 si no tiene
    private record Alcance(boolean todos, Set<Long> sedes, Long idUsuario, Long idPersona) {}

    private Alcance alcance() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sesión no válida");
        Usuario u = usuarioRepository.findByCorreoIgnoreCase(auth.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Usuario no encontrado"));
        boolean admin = u.getRoles().stream().anyMatch(r -> "ADMIN".equalsIgnoreCase(r.getNombre()));
        boolean revisor = auth.getAuthorities().stream().anyMatch(x -> "SOLICITUDES_AUTORIZAR".equals(x.getAuthority()));
        Set<Long> sedes = u.getSedes().stream().map(Sede::getIdSede).collect(Collectors.toSet());
        Long idPersona = u.getPersona() != null && u.getPersona().getIdPersona() != null ? u.getPersona().getIdPersona() : -1L;
        if (admin && sedes.isEmpty()) return new Alcance(true, Set.of(), u.getIdUsuario(), idPersona);
        if (admin || revisor) return new Alcance(false, sedes, u.getIdUsuario(), idPersona);
        return new Alcance(false, Set.of(), u.getIdUsuario(), idPersona);
    }

    private Map<String, Object> resumen(Documento doc) {
        Map<String, Object> r = new LinkedHashMap<>();
        Map<String, Object> d = doc.getDatos() == null ? Map.of() : doc.getDatos();
        r.put("idDocumento", doc.getIdDocumento());
        r.put("tipo", doc.getTipo());
        r.put("folio", doc.getFolio());
        r.put("estado", doc.getEstado());
        r.put("idSolicitud", doc.getIdSolicitud());
        r.put("idBien", doc.getIdBien());
        r.put("fechaCreacion", doc.getFechaCreacion());
        r.put("sede", d.get("sede"));
        r.put("solicito", d.get("solicito"));
        r.put("autorizo", d.get("autorizo"));
        r.put("firmado", d.get("firmas") instanceof Map<?, ?> fm && !fm.isEmpty());
        if (d.get("titulo") != null) {
            r.put("clave", d.get("sede"));
            r.put("descripcion", d.get("titulo"));
        }
        r.put("idLevantamiento", doc.getIdLevantamiento());
        r.put("idPersona", doc.getIdPersona());
        if (RequisicionService.TIPO.equals(doc.getTipo())) {
            Object nombres = d.get("nombres");
            r.put("solicito", d.get("solicitante"));
            r.put("autorizo", nombres instanceof Map<?, ?> nm ? nm.get("autorizo") : null);
            r.put("clave", d.get("area"));
            Object ps = d.get("partidas");
            String desc = "";
            if (ps instanceof List<?> l) desc = l.stream().filter(x -> x instanceof Map).limit(3)
                    .map(x -> ((Map<?, ?>) x).get("descripcion") + " ×" + ((Map<?, ?>) x).get("cantidad"))
                    .collect(Collectors.joining(", ")) + (l.size() > 3 ? " y " + (l.size() - 3) + " más" : "");
            r.put("descripcion", desc);
            return r;
        }
        if ("RESGUARDO".equals(doc.getTipo()) || "RESGUARDO_VEHICULAR".equals(doc.getTipo())) {
            Object p = d.get("persona");
            String nombre = p instanceof Map<?, ?> pm && pm.get("nombre") != null ? String.valueOf(pm.get("nombre")) : "";
            r.put("persona", nombre);
            r.put("totalBienes", d.get("totalBienes"));
            r.put("levantamiento", d.get("levantamiento"));
            r.put("clave", nombre);
            // Los de la pestaña Resguardo individual no vienen de un levantamiento
            r.put("descripcion", d.get("totalBienes") + ("RESGUARDO_VEHICULAR".equals(doc.getTipo()) ? " vehículos · " : " bienes · ") + (d.get("levantamiento") != null ? d.get("levantamiento")
                    : d.get("firma") != null ? "Firmado" : "Pendiente de firma"));
            r.put("firmado", d.get("firma") != null);
            return r;
        }
        Object filas = d.get("filas");
        if (filas instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> f) {
            r.put("clave", f.get("inventario"));
            r.put("descripcion", l.size() == 1 ? f.get("descripcion") : f.get("descripcion") + " y " + (l.size() - 1) + " bienes más");
            r.put("totalBienes", l.size());
        }
        return r;
    }

    // ---------- Utilidades ----------

    // Renglón de la tabla como en el formato en papel: descripción (artículo y características) y modelo/serie
    private static Map<String, Object> filaBien(Bien b) {
        Map<String, Object> fila = new LinkedHashMap<>();
        fila.put("inventario", texto(b.getClave()));
        fila.put("descripcion", unir(" ", b.getArticulo(), b.getCaracteristicas()));
        String ms = unir(" / ", b.getMarca() != null ? b.getMarca().getNombreMarca() : null, b.getModelo(), b.getNumeroSerie());
        fila.put("modeloSerie", ms.isBlank() ? "SIN MODELO" : ms);
        fila.put("piezas", b.getCantidadPiezas() != null ? b.getCantidadPiezas() : 1);
        fila.put("estado", texto(b.getEstadoFisico()));
        return fila;
    }

    // Solicitó y autorizó con su cargo; validó siempre el Jefe de Recursos Materiales
    private static void ponerFirmantes(Map<String, Object> d, Usuario solicitante, Usuario autorizo) {
        d.put("solicito", nombre(solicitante));
        d.put("solicitoCargo", cargo(solicitante));
        d.put("autorizo", nombre(autorizo));
        d.put("autorizoCargo", cargo(autorizo));
        d.put("valido", VALIDO_NOMBRE);
        d.put("validoCargo", VALIDO_CARGO);
    }

    // Autorizó: la persona designada de la sede, con el cargo que tiene en el catálogo de personas.
    // Si la sede no tiene designada, se queda como estaba (quien autorizó en DOZZER).
    private void ponerAutorizaDeSede(Map<String, Object> d, Sede sede) {
        List<String> nombres = sede == null ? null : AUTORIZA_POR_SEDE.get(sinAcentos(sede.getNombreSede()));
        if (nombres == null || nombres.isEmpty()) return;
        List<Persona> personas = personaRepository.findByEstatusTrue();
        List<Map<String, Object>> opciones = new ArrayList<>();
        for (String n : nombres) {
            String cargo = VALIDO_NOMBRE.equals(n) ? VALIDO_CARGO : personas.stream()
                    .filter(p -> mismaPersona(n, p.getNombreCompleto()))
                    .map(p -> p.getPuesto() != null ? texto(p.getPuesto().getNombrePuesto()) : "")
                    .findFirst().orElse("");
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("nombre", n);
            o.put("cargo", cargo);
            opciones.add(o);
        }
        // Si ya está una de las opciones (p. ej. la eligieron en Firmas), se respeta
        Object actual = d.get("autorizo");
        Map<String, Object> elegida = opciones.stream()
                .filter(o -> o.get("nombre").equals(actual)).findFirst().orElse(opciones.get(0));
        d.put("autorizo", elegida.get("nombre"));
        d.put("autorizoCargo", elegida.get("cargo"));
        if (opciones.size() > 1) d.put("autorizoOpciones", opciones); else d.remove("autorizoOpciones");
    }

    private static boolean tieneAutorizaDeSede(Sede sede) {
        return sede != null && AUTORIZA_POR_SEDE.containsKey(sinAcentos(sede.getNombreSede()));
    }

    // Mismo nombre sin importar acentos, mayúsculas ni una letra doble (Vanessa / Vanesa)
    private static boolean mismaPersona(String a, String b) {
        return b != null && sinAcentos(a).replaceAll("(.)\\1", "$1").equals(sinAcentos(b).replaceAll("(.)\\1", "$1"));
    }

    private static String sinAcentos(String s) {
        if (s == null) return "";
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private static String cargo(Usuario u) {
        if (u == null || u.getPersona() == null || u.getPersona().getPuesto() == null) return "";
        return texto(u.getPersona().getPuesto().getNombrePuesto());
    }

    // Prefijo de la sede (CE) + consecutivo de 4 dígitos, propio de cada tipo de formato y prefijo
    private String siguienteFolio(String tipo, Sede sede) {
        String prefijo = sede != null && sede.getPrefijoClave() != null && !sede.getPrefijoClave().isBlank()
                ? sede.getPrefijoClave().trim().toUpperCase(new Locale("es", "MX")) : "DZ";
        // Se revisan todos los formatos del tipo (no solo los de la sede): dos sedes sin prefijo comparten "DZ"
        // y el folio es único por tipo
        List<Documento> previos = documentoRepository.findByTipoOrderByIdDocumentoDesc(tipo);
        java.util.regex.Pattern patron = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(prefijo) + "(\\d{4,})");
        int mayor = 0;
        for (Documento x : previos) {
            if (x.getFolio() == null) continue;
            java.util.regex.Matcher m = patron.matcher(x.getFolio().trim().toUpperCase(new Locale("es", "MX")));
            if (m.matches()) mayor = Math.max(mayor, Integer.parseInt(m.group(1)));
        }
        return prefijo + String.format("%04d", mayor + 1);
    }

    private static String limitar(Object v, int max) {
        String s = v == null ? "" : String.valueOf(v).trim();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static Map<String, Object> campo(String etiqueta, String valor) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("etiqueta", etiqueta);
        m.put("valor", valor == null ? "" : valor);
        return m;
    }

    private static Map<String, Object> contacto(String nombre, String correo, String rol) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nombre", nombre == null ? correo : nombre);
        m.put("correo", correo == null ? "" : correo.toLowerCase());
        m.put("rol", rol);
        return m;
    }

    private static String nombre(Usuario u) {
        if (u == null) return "";
        return u.getPersona() != null && u.getPersona().getNombreCompleto() != null
                ? u.getPersona().getNombreCompleto() : u.getCorreo();
    }

    private static String texto(String v) { return v == null ? "" : v; }

    private static String unir(String sep, String... partes) {
        return Arrays.stream(partes).filter(p -> p != null && !p.isBlank()).collect(Collectors.joining(sep));
    }
}
