package com.dozzer.service.impl;

import com.dozzer.entity.Documento;
import com.dozzer.entity.Usuario;
import com.dozzer.repository.DocumentoRepository;
import com.dozzer.repository.SedeRepository;
import com.dozzer.repository.UsuarioRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

// Camino de una requisición con validación:
// POR_REVISAR (revisor de la sede) -> EN_JEFE -> EN_DIRECCION -> EN_COMPRAS (se fija el costo) -> POR_COMPRAR -> COMPRADA -> RECIBIDA
// Con existencia: EN_COMPRAS/POR_COMPRAR -> CONSULTA_STOCK (inventario valida) -> SURTIDA
// Si un jefe la rechaza regresa a POR_REVISAR con el motivo. Cada cambio sube la versión y borra las firmas.
@Service
public class RequisicionFlujoService {

    private static final Logger log = LoggerFactory.getLogger(RequisicionFlujoService.class);
    private static final ZoneId MX = ZoneId.of("America/Mexico_City");
    private static final DateTimeFormatter FECHA = DateTimeFormatter.ofPattern("dd/MM/yy");
    public static final Set<String> FUNCIONES = Set.of("REVISOR", "COMPRAS_MAYOR", "COMPRAS_MENOR", "INVENTARIO");
    // Estados en los que el formato ya tiene todas sus firmas
    public static final Set<String> VALIDADAS = Set.of("EN_COMPRAS", "CONSULTA_STOCK", "POR_COMPRAR", "COMPRADA", "SURTIDA", "RECIBIDA");

    @Autowired private DocumentoRepository documentos;
    @Autowired private UsuarioRepository usuarios;
    @Autowired private SedeRepository sedes;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PushService push;
    @Autowired private CorreoService correo;
    @Autowired private RequisicionFirmanteService firmantes;
    @Autowired private FotoStorageService fotos;
    @Value("${app.frontend-url}") private String sitio;
    @Value("${app.requisiciones.limite}") private BigDecimal limite;

    // ---------- Quién puede qué ----------

    public static boolean esDeFlujo(Documento d) { return d.getDatos() != null && d.getDatos().get("flujo") != null; }

    // La sede usa la validación nueva cuando ya tiene jefe y dirección dados de alta; si no, sigue el proceso anterior
    public boolean activoEn(Long idSede) {
        if (idSede == null) return false;
        Integer n = jdbc.queryForObject("select count(distinct nivel) from requisicion_firmantes where activo and (id_sede is null or id_sede = ?)", Integer.class, idSede);
        return n != null && n >= 2;
    }

    private static boolean admin(Usuario u, Long idSede) {
        return u.getRoles().stream().anyMatch(r -> "ADMIN".equalsIgnoreCase(r.getNombre()))
                && (u.getSedes().isEmpty() || u.getSedes().stream().anyMatch(s -> s.getIdSede().equals(idSede)));
    }

    // Funciones de una persona: función -> sedes (null = todas)
    public Map<String, Set<Long>> funcionesDe(Usuario u) {
        Map<String, Set<Long>> r = new HashMap<>();
        RowCallbackHandler fila = rs -> {
            long s = rs.getLong("id_sede");
            r.computeIfAbsent(rs.getString("funcion"), k -> new HashSet<>()).add(rs.wasNull() ? null : s);
        };
        jdbc.query("select funcion, id_sede from requisicion_responsables where id_usuario = ?", fila, u.getIdUsuario());
        return r;
    }

    private static boolean tiene(Usuario u, Map<String, Set<Long>> fs, String funcion, Long idSede) {
        Set<Long> s = fs.get(funcion);
        return admin(u, idSede) || (s != null && (s.contains(null) || s.contains(idSede)));
    }

    public boolean puedeVer(Usuario u, Map<String, Set<Long>> fs, Documento d) {
        Long s = d.getIdSede();
        if (u.getIdUsuario().equals(d.getIdUsuarioSolicitante()) || tiene(u, fs, "REVISOR", s)) return true;
        // Compras e inventario la ven hasta que Dirección la aprueba
        return d.getDatos().get("pasoACompras") != null
                && (tiene(u, fs, "COMPRAS_MAYOR", s) || tiene(u, fs, "COMPRAS_MENOR", s) || tiene(u, fs, "INVENTARIO", s));
    }

    // Lo que esta persona puede hacer ahora mismo con la requisición
    public List<String> acciones(Usuario u, Map<String, Set<Long>> fs, Documento d) {
        Long s = d.getIdSede();
        boolean revisor = tiene(u, fs, "REVISOR", s), mayor = tiene(u, fs, "COMPRAS_MAYOR", s),
                menor = tiene(u, fs, "COMPRAS_MENOR", s), inventario = tiene(u, fs, "INVENTARIO", s);
        List<String> a = new ArrayList<>();
        switch (d.getEstado()) {
            case "POR_REVISAR" -> { if (revisor) a.addAll(List.of("enviar", "editar", "rechazar")); }
            case "EN_JEFE", "EN_DIRECCION" -> { if (revisor) a.addAll(List.of("enlace", "regresar")); }
            case "EN_COMPRAS" -> {
                if (mayor) a.addAll(List.of("costo", "stock", "rechazar"));
            }
            case "CONSULTA_STOCK" -> { if (inventario) a.add("responderStock"); }
            case "POR_COMPRAR" -> {
                if ("COMPRAS_MAYOR".equals(d.getDatos().get("comprador")) ? mayor : menor) a.addAll(List.of("comprar", "stock", "rechazar"));
            }
            case "COMPRADA" -> { if (inventario) a.add("recibir"); }
            default -> { }
        }
        return a;
    }

    public List<Map<String, Object>> eventos(Long idDocumento) {
        return jdbc.queryForList("select fecha, quien, texto from requisicion_eventos where id_documento = ? order by id_evento", idDocumento);
    }

    // ---------- Alta ----------

    // Evita folios repetidos si dos personas piden al mismo tiempo
    public String siguienteFolio() {
        jdbc.execute("select pg_advisory_xact_lock(410100)");
        long n = documentos.countByTipo(RequisicionService.TIPO) + 1;
        String folio;
        do { folio = "RQ-" + String.format("%04d", n++); } while (documentos.existsByFolio(folio));
        return folio;
    }

    public void iniciar(Documento doc, String quien, String origen) {
        evento(doc.getIdDocumento(), quien, "Hizo la solicitud " + origen);
        avisar("REVISOR", doc, "Nueva requisición por revisar");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> datosQr(String codigo) {
        Long idSede = sedeDeQr(codigo);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sede", nombreSede(idSede));
        r.put("areas", jdbc.queryForList("select distinct trim(nombre_departamento) from cat_departamentos where coalesce(estatus, true) "
                + "and trim(nombre_departamento) <> '' order by 1", String.class));
        return r;
    }

    private Long sedeDeQr(String codigo) {
        List<Long> l = jdbc.queryForList("select id_sede from requisicion_qr where codigo = ?", Long.class, codigo);
        if (l.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Este código QR no es válido. Pide el actual en tu oficina.");
        return l.get(0);
    }

    // "foto" ya viene subida (o null)
    @Transactional
    public Map<String, Object> crearDesdeQr(String codigo, Map<String, Object> in, String foto) {
        Long idSede = sedeDeQr(codigo);
        Map<String, Object> d = new LinkedHashMap<>();
        String nombre = RequisicionService.limpio(in.get("nombre"), 120);
        if (nombre.length() < 5) throw error(HttpStatus.BAD_REQUEST, "Escribe tu nombre completo");
        d.put("formato", "FA-04-01-02");
        d.put("revision", "3");
        d.put("flujo", 2);
        d.put("version", 1);
        d.put("origen", "QR");
        d.put("sede", nombreSede(idSede));
        d.put("solicitante", nombre);
        d.put("numeroEmpleado", RequisicionService.limpio(in.get("numeroEmpleado"), 20));
        d.put("fechaEmision", hoy());
        contenido(d, in);
        String firma = RequisicionService.firmaValida(in.get("firma"));
        if (firma == null) throw error(HttpStatus.BAD_REQUEST, "Falta tu firma");
        d.put("firmas", Map.of("solicito", firma));
        d.put("nombres", Map.of("solicito", nombre));
        if (foto != null) d.put("fotoKey", foto);

        Documento doc = new Documento();
        doc.setTipo(RequisicionService.TIPO);
        doc.setEstado("POR_REVISAR");
        doc.setIdSede(idSede);
        doc.setFechaCreacion(LocalDateTime.now());
        doc.setFolio(siguienteFolio());
        d.put("folio", doc.getFolio());
        doc.setDatos(d);
        documentos.saveAndFlush(doc);
        String token = RequisicionFirmanteService.aleatorio(18);
        jdbc.update("insert into requisicion_seguimiento (token_hash, id_documento) values (?, ?)", RequisicionFirmanteService.hash(token), doc.getIdDocumento());
        iniciar(doc, nombre, "con el código QR");
        return Map.of("folio", doc.getFolio(), "seguimiento", token);
    }

    // Lo que capturó el empleado y el revisor puede corregir
    private void contenido(Map<String, Object> d, Map<String, Object> in) {
        String area = RequisicionService.limpio(in.get("area"), 80), cargo = RequisicionService.limpio(in.get("cargo"), 80),
                motivo = RequisicionService.limpio(in.get("motivo"), 300);
        if (area.isBlank()) throw error(HttpStatus.BAD_REQUEST, "Indica el área");
        if (cargo.isBlank()) throw error(HttpStatus.BAD_REQUEST, "Indica el cargo");
        if (motivo.isBlank()) throw error(HttpStatus.BAD_REQUEST, "Explica para qué se necesita");
        LocalDate para;
        try { para = LocalDate.parse(String.valueOf(in.get("fechaRequerida"))); }
        catch (Exception e) { throw error(HttpStatus.BAD_REQUEST, "Indica para cuándo se necesita"); }
        // Al corregir se respeta la fecha original aunque ya haya pasado
        if (para.isBefore(LocalDate.now(MX)) && !para.toString().equals(d.get("fechaRequerida")))
            throw error(HttpStatus.BAD_REQUEST, "La fecha requerida no puede ser anterior a hoy");
        d.put("area", area);
        d.put("cargo", cargo);
        d.put("proyecto", RequisicionService.limpio(in.get("proyecto"), 120));
        d.put("motivo", motivo);
        d.put("fechaRequerida", para.toString());
        d.put("partidas", RequisicionService.validarPartidas(in.get("partidas")));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> seguimiento(String token) {
        List<Long> l = jdbc.queryForList("select id_documento from requisicion_seguimiento where token_hash = ?", Long.class, RequisicionFirmanteService.hash(token));
        Documento doc = l.isEmpty() ? null : documentos.findById(l.get(0)).orElse(null);
        if (doc == null) throw error(HttpStatus.NOT_FOUND, "Solicitud no encontrada");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("folio", doc.getFolio());
        r.put("estado", doc.getEstado());
        r.put("resumen", RequisicionService.resumenPartidas(RequisicionService.partidasDe(doc)));
        r.put("motivoRechazo", "RECHAZADA".equals(doc.getEstado()) ? doc.getDatos().get("motivoRechazo") : null);
        return r;
    }

    // ---------- Pasos dentro de la app ----------

    @Transactional
    public Map<String, Object> accion(Long id, String accion, Map<String, Object> entrada) {
        Map<String, Object> in = entrada == null ? Map.of() : entrada;
        Documento doc = bloquear(id);
        Usuario u = actual();
        if (!esDeFlujo(doc) || !acciones(u, funcionesDe(u), doc).contains(accion))
            throw error(HttpStatus.CONFLICT, "Ya no puedes hacer esto: la requisición cambió o le toca a otra persona");
        Map<String, Object> d = new LinkedHashMap<>(doc.getDatos());
        String yo = nombre(u), nota = RequisicionService.limpio(in.get("nota"), 300);
        String fin = nota.isBlank() ? "" : ": " + nota;
        Map<String, Object> extra = new LinkedHashMap<>();

        switch (accion) {
            case "editar" -> {
                contenido(d, in);
                d.put("version", version(d) + 1);
                guardar(doc, d, "POR_REVISAR", yo, "Corrigió la solicitud");
            }
            case "enviar" -> {
                Map<String, Object> jefe = firmante(in.get("idJefe"), "JEFE", doc.getIdSede());
                Map<String, Object> dir = firmante(in.get("idDireccion"), "DIRECCION", doc.getIdSede());
                quitarValidacion(d);
                d.remove("motivoDevuelto");
                d.remove("devueltoPor");
                d.put("idJefe", jefe.get("id_firmante"));
                d.put("nombreJefe", jefe.get("nombre"));
                d.put("idDireccion", dir.get("id_firmante"));
                d.put("nombreDireccion", dir.get("nombre"));
                d.put("reviso", yo);
                guardar(doc, d, "EN_JEFE", yo, "Revisó y envió a validación de " + jefe.get("nombre"));
                mandarEnlace(doc, jefe, extra);
            }
            case "enlace" -> mandarEnlace(doc, firmanteDelPaso(doc), extra);
            case "regresar" -> {
                quitarValidacion(d);
                guardar(doc, d, "POR_REVISAR", yo, "La regresó a revisión; se quitaron las firmas de validación");
            }
            case "rechazar" -> {
                String motivo = RequisicionService.limpio(in.get("motivo"), 300);
                if (motivo.isBlank()) throw error(HttpStatus.BAD_REQUEST, "Escribe el motivo");
                boolean validada = VALIDADAS.contains(doc.getEstado());
                d.put("motivoRechazo", motivo);
                d.put("rechazoPor", yo);
                d.put("fechaRechazo", hoy());
                guardar(doc, d, "RECHAZADA", yo, "Rechazó la requisición: " + motivo);
                if (validada) {
                    avisar("INVENTARIO", doc, "Compras rechazó una requisición");
                    avisar("REVISOR", doc, "Compras rechazó una requisición");
                }
                avisarSolicitante(doc, "Tu requisición fue rechazada");
            }
            case "costo" -> {
                BigDecimal c;
                try { c = new BigDecimal(String.valueOf(in.get("costo"))); } catch (Exception e) { c = BigDecimal.ZERO; }
                // El tope se revisa antes de redondear (un exponente enorme no debe llegar a setScale)
                if (c.compareTo(new BigDecimal("0.01")) < 0 || c.compareTo(new BigDecimal("100000000")) > 0)
                    throw error(HttpStatus.BAD_REQUEST, "Escribe el costo total");
                c = c.setScale(2, RoundingMode.HALF_UP);
                String comprador = c.compareTo(limite) > 0 ? "COMPRAS_MAYOR" : "COMPRAS_MENOR";
                d.put("costo", c);
                d.put("costoPor", yo);
                d.put("comprador", comprador);
                guardar(doc, d, "POR_COMPRAR", yo, "Fijó el costo en $" + c.toPlainString() + " · " + ("COMPRAS_MAYOR".equals(comprador) ? "compra mayor" : "compra menor"));
                avisar(comprador, doc, "Requisición por comprar: $" + c.toPlainString());
                avisar("INVENTARIO", doc, "Compras fijó el costo: $" + c.toPlainString());
            }
            case "stock" -> {
                d.put("notaStock", nota);
                guardar(doc, d, "CONSULTA_STOCK", yo, "Preguntó a inventario si hay en existencia" + fin);
                avisar("INVENTARIO", doc, "¿Hay en existencia? Compras necesita tu respuesta");
            }
            case "responderStock" -> {
                if (!(in.get("hay") instanceof Boolean hay)) throw error(HttpStatus.BAD_REQUEST, "Indica si hay en existencia");
                d.put("stock", hay ? "SI" : "NO");
                String siguiente = d.get("costo") == null ? "COMPRAS_MAYOR" : String.valueOf(d.get("comprador"));
                if (hay) {
                    guardar(doc, d, "SURTIDA", yo, "Validó la entrega desde existencia" + fin);
                    avisar(siguiente, doc, "Sí hay en existencia: no se compra");
                    avisar("REVISOR", doc, "Requisición surtida de existencia");
                    avisarSolicitante(doc, "Tu requisición se surte de existencia ✅");
                } else {
                    guardar(doc, d, d.get("costo") == null ? "EN_COMPRAS" : "POR_COMPRAR", yo, "Confirmó que no hay en existencia" + fin);
                    avisar(siguiente, doc, "No hay en existencia: sigue la compra");
                }
            }
            case "comprar" -> {
                d.put("notaCompra", nota);
                d.put("compro", yo);
                guardar(doc, d, "COMPRADA", yo, "Realizó la compra" + fin);
                avisar("INVENTARIO", doc, "Compra realizada: falta recibirla");
                avisar("REVISOR", doc, "Compra realizada");
                avisarSolicitante(doc, "Tu requisición ya se compró ✅");
            }
            case "recibir" -> {
                guardar(doc, d, "RECIBIDA", yo, "Recibió la compra" + fin);
                avisar("REVISOR", doc, "Compra recibida");
                avisarSolicitante(doc, "Ya llegó lo que pediste ✅");
            }
            default -> throw error(HttpStatus.BAD_REQUEST, "Acción no válida");
        }
        return extra;
    }

    private static void quitarValidacion(Map<String, Object> d) {
        for (String k : List.of("firmas", "nombres", "fechas")) {
            Map<String, Object> m = copia(d.get(k));
            m.remove("autorizo");
            m.remove("aprobo");
            d.put(k, m);
        }
        d.put("version", version(d) + 1);
    }

    private Map<String, Object> firmanteDelPaso(Documento doc) {
        boolean jefe = "EN_JEFE".equals(doc.getEstado());
        return firmante(doc.getDatos().get(jefe ? "idJefe" : "idDireccion"), jefe ? "JEFE" : "DIRECCION", doc.getIdSede());
    }

    private Map<String, Object> firmante(Object id, String nivel, Long idSede) {
        long n;
        try { n = Long.parseLong(String.valueOf(id)); } catch (Exception e) { n = -1; }
        List<Map<String, Object>> l = jdbc.queryForList("select id_firmante, nombre, correo, (pin_hash is not null) registrado from requisicion_firmantes "
                + "where id_firmante = ? and nivel = ? and activo and (id_sede is null or id_sede = ?)", n, nivel, idSede);
        if (l.isEmpty()) throw error(HttpStatus.BAD_REQUEST, "JEFE".equals(nivel) ? "Elige a un jefe de proyecto activo" : "Elige a alguien activo de alta dirección");
        return l.get(0);
    }

    private void mandarEnlace(Documento doc, Map<String, Object> f, Map<String, Object> extra) {
        String token = firmantes.crearEnlace(((Number) f.get("id_firmante")).longValue(), doc.getIdDocumento());
        boolean enviado = correo.enviarDespues((String) f.get("correo"), "Requisición " + doc.getFolio() + " por validar",
                "Hola, " + f.get("nombre") + ".\n" + doc.getDatos().get("solicitante") + " solicita: "
                        + RequisicionService.resumenPartidas(RequisicionService.partidasDe(doc)) + ".\nEste enlace es personal y vence en 7 días.",
                "Revisar y decidir", sitio + "/firmar.html#t=" + token);
        extra.put("enlace", token);
        extra.put("firmante", f.get("nombre"));
        extra.put("registrado", f.get("registrado"));
        extra.put("correoEnviado", enviado);
    }

    public List<Map<String, Object>> firmantesPara(Long idSede) {
        return jdbc.queryForList("select id_firmante, nivel, nombre, cargo, (pin_hash is not null) registrado from requisicion_firmantes "
                + "where activo and (id_sede is null or id_sede = ?) order by nombre", idSede);
    }

    // ---------- Lo que ve y decide quien firma por enlace ----------

    @Transactional(readOnly = true)
    public List<Map<String, Object>> pendientesDe(Long idFirmante) {
        return documentos.findByTipoOrderByIdDocumentoDesc(RequisicionService.TIPO).stream()
                .filter(d -> leToca(d, idFirmante))
                .map(d -> {
                    Map<String, Object> x = d.getDatos(), r = new LinkedHashMap<>();
                    r.put("id", d.getIdDocumento());
                    for (String k : List.of("folio", "version", "solicitante", "area", "cargo", "sede", "proyecto", "motivo", "fechaRequerida", "partidas", "reviso"))
                        r.put(k, x.get(k));
                    if ("EN_DIRECCION".equals(d.getEstado())) r.put("autorizo", copia(x.get("nombres")).get("autorizo"));
                    r.put("foto", x.get("fotoKey") == null ? null : fotos.urlGrande(String.valueOf(x.get("fotoKey"))));
                    return r;
                }).toList();
    }

    private static boolean leToca(Documento d, Long idFirmante) {
        if (!esDeFlujo(d)) return false;
        Object id = "EN_JEFE".equals(d.getEstado()) ? d.getDatos().get("idJefe") : "EN_DIRECCION".equals(d.getEstado()) ? d.getDatos().get("idDireccion") : null;
        return id != null && String.valueOf(id).equals(String.valueOf(idFirmante));
    }

    // items: {id, version} tal como se vieron en pantalla. Se aplican todas o ninguna.
    @Transactional
    public Map<String, Object> decidir(Long idFirmante, List<long[]> items, boolean aprobar, String motivo, String metodo) {
        if (items.isEmpty() || items.size() > 50) throw error(HttpStatus.BAD_REQUEST, "Elige al menos una requisición");
        String porque = RequisicionService.limpio(motivo, 300);
        if (!aprobar && porque.isBlank()) throw error(HttpStatus.BAD_REQUEST, "Escribe el motivo");
        Map<String, Object> f = jdbc.queryForMap("select nombre, correo, firma from requisicion_firmantes where id_firmante = ? and activo", idFirmante);
        String quien = (String) f.get("nombre");
        List<String> folios = new ArrayList<>();
        Map<Object, Map<String, Object>> siguientes = new LinkedHashMap<>();
        // Siempre en el mismo orden, para que dos personas firmando a la vez no se estorben
        for (long[] it : items.stream().sorted(Comparator.comparingLong(x -> x[0])).toList()) {
            Documento doc = bloquear(it[0]);
            if (!leToca(doc, idFirmante) || version(doc.getDatos()) != it[1])
                throw error(HttpStatus.CONFLICT, "Una requisición cambió o ya se resolvió. Vuelve a revisar la lista.");
            boolean jefe = "EN_JEFE".equals(doc.getEstado());
            Map<String, Object> d = new LinkedHashMap<>(doc.getDatos());
            if (!aprobar) {
                quitarValidacion(d);
                d.put("motivoDevuelto", porque);
                d.put("devueltoPor", quien);
                guardar(doc, d, "POR_REVISAR", quien, "No la aprobó (con su " + metodo + "): " + porque);
                avisar("REVISOR", doc, quien + " no aprobó la requisición");
            } else {
                String lugar = jefe ? "autorizo" : "aprobo";
                poner(d, "firmas", lugar, f.get("firma"));
                poner(d, "nombres", lugar, quien);
                poner(d, "fechas", lugar, hoy());
                if (!jefe) d.put("pasoACompras", true);
                guardar(doc, d, jefe ? "EN_DIRECCION" : "EN_COMPRAS", quien, (jefe ? "Autorizó" : "Aprobó") + " con su " + metodo);
                if (jefe) {
                    enviarADireccion(doc, siguientes);
                    avisar("REVISOR", doc, "El jefe autorizó: sigue la firma de Dirección");
                } else {
                    avisar("COMPRAS_MAYOR", doc, "Requisición validada: falta el costo");
                    avisar("INVENTARIO", doc, "Requisición validada: pasó a Compras");
                    avisar("REVISOR", doc, "Requisición validada: pasó a Compras");
                    avisarSolicitante(doc, "Tu requisición fue aprobada ✅");
                }
            }
            folios.add(doc.getFolio());
        }
        String lista = String.join(", ", folios);
        correo.enviarDespues((String) f.get("correo"), (aprobar ? "Aprobaste " : "No aprobaste ") + lista,
                "Se registró tu decisión con tu " + metodo + ": " + lista + ".\nSi no fuiste tú, avisa de inmediato al administrador de DOZZER.", null, null);
        return Map.of("ok", true, "folios", folios, "siguientes", new ArrayList<>(siguientes.values()));
    }

    // Cadena de mando: el jefe que autoriza le pasa el enlace a Dirección por WhatsApp, sin regresar al revisor.
    // Un solo enlace por persona aunque se autoricen varias. Tener el enlace no permite firmar: hace falta el PIN o la huella de Dirección.
    @SuppressWarnings("unchecked")
    private void enviarADireccion(Documento doc, Map<Object, Map<String, Object>> siguientes) {
        try {
            Map<String, Object> dir = firmanteDelPaso(doc);
            Map<String, Object> s = siguientes.get(dir.get("id_firmante"));
            if (s == null) {
                Map<String, Object> extra = new HashMap<>();
                mandarEnlace(doc, dir, extra);
                s = new LinkedHashMap<>();
                s.put("nombre", dir.get("nombre"));
                s.put("enlace", extra.get("enlace"));
                s.put("folios", new ArrayList<String>());
                siguientes.put(dir.get("id_firmante"), s);
            }
            ((List<String>) s.get("folios")).add(doc.getFolio());
        } catch (ResponseStatusException e) {
            log.warn("{}: quien aprueba por dirección ya no está activo", doc.getFolio());
        }
    }

    // ---------- Utilidades ----------

    Documento bloquear(Long id) {
        if (jdbc.queryForList("select id_documento from documentos where id_documento = ? and tipo = ? for update", Long.class, id, RequisicionService.TIPO).isEmpty())
            throw error(HttpStatus.NOT_FOUND, "Requisición no encontrada");
        return documentos.findById(id).orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Requisición no encontrada"));
    }

    private void guardar(Documento doc, Map<String, Object> d, String estado, String quien, String texto) {
        doc.setDatos(d);
        doc.setEstado(estado);
        documentos.saveAndFlush(doc);
        evento(doc.getIdDocumento(), quien, texto);
    }

    private void evento(Long id, String quien, String texto) {
        jdbc.update("insert into requisicion_eventos (id_documento, fecha, quien, texto) values (?, now(), ?, ?)", id, quien,
                texto.length() > 600 ? texto.substring(0, 600) : texto);
    }

    // Avisa a los responsables de esa función en la sede; si nadie la tiene asignada, a los administradores
    private void avisar(String funcion, Documento doc, String titulo) {
        Set<Long> ids = new HashSet<>(jdbc.queryForList("select r.id_usuario from requisicion_responsables r join usuarios u on u.id_usuario = r.id_usuario "
                + "where u.activo and r.funcion = ? and (r.id_sede is null or r.id_sede = ?)", Long.class, funcion, doc.getIdSede()));
        if (ids.isEmpty())
            ids = usuarios.findByActivoTrue().stream().filter(x -> admin(x, doc.getIdSede())).map(Usuario::getIdUsuario).collect(Collectors.toSet());
        mandarPush(ids, titulo, doc);
    }

    private void avisarSolicitante(Documento doc, String titulo) {
        if (doc.getIdUsuarioSolicitante() != null) mandarPush(Set.of(doc.getIdUsuarioSolicitante()), titulo, doc);
    }

    private void mandarPush(Set<Long> ids, String titulo, Documento doc) {
        push.enviarDespues(ids, titulo, doc.getFolio() + " · " + doc.getDatos().get("solicitante") + " · "
                + RequisicionService.resumenPartidas(RequisicionService.partidasDe(doc)), "/?ir=requisiciones", "requisicion-" + doc.getIdDocumento());
    }

    private Usuario actual() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return usuarios.findByCorreoIgnoreCase(auth == null ? "" : auth.getName()).orElseThrow(() -> error(HttpStatus.UNAUTHORIZED, "Sesión no válida"));
    }

    @Transactional(readOnly = true)
    public void exigirRevisor(Long idSede) {
        Usuario u = actual();
        if (!tiene(u, funcionesDe(u), "REVISOR", idSede)) throw error(HttpStatus.FORBIDDEN, "No revisas requisiciones de esta sede");
    }

    // Sedes cuyo QR puede ver e imprimir esta persona
    @Transactional
    public List<Map<String, Object>> misQr() {
        Usuario u = actual();
        Map<String, Set<Long>> fs = funcionesDe(u);
        List<Map<String, Object>> r = new ArrayList<>();
        sedes.findAll().stream().filter(s -> Boolean.TRUE.equals(s.getEstatus()) && tiene(u, fs, "REVISOR", s.getIdSede()))
                .sorted(Comparator.comparing(s -> String.valueOf(s.getNombreSede()))).forEach(s -> {
                    jdbc.update("insert into requisicion_qr (id_sede, codigo) values (?, ?) on conflict (id_sede) do nothing", s.getIdSede(), RequisicionFirmanteService.aleatorio(9));
                    r.add(Map.of("idSede", s.getIdSede(), "sede", s.getNombreSede(),
                            "codigo", jdbc.queryForObject("select codigo from requisicion_qr where id_sede = ?", String.class, s.getIdSede())));
                });
        return r;
    }

    private String nombreSede(Long id) { return sedes.findById(id).map(s -> s.getNombreSede()).orElse(""); }

    private static String nombre(Usuario u) {
        return u.getPersona() != null && u.getPersona().getNombreCompleto() != null ? u.getPersona().getNombreCompleto() : u.getCorreo();
    }

    private static String hoy() { return LocalDate.now(MX).format(FECHA); }

    private static long version(Map<String, Object> d) { return d.get("version") instanceof Number n ? n.longValue() : 1; }

    private static Map<String, Object> copia(Object o) {
        Map<String, Object> r = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> m) m.forEach((k, v) -> r.put(String.valueOf(k), v));
        return r;
    }

    private static void poner(Map<String, Object> d, String grupo, String k, Object v) {
        Map<String, Object> m = copia(d.get(grupo));
        m.put(k, v);
        d.put(grupo, m);
    }

    private static ResponseStatusException error(HttpStatus s, String m) { return new ResponseStatusException(s, m); }
}
