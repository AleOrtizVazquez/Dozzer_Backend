package com.dozzer.service.impl;

import com.dozzer.entity.Persona;
import com.dozzer.entity.Rol;
import com.dozzer.entity.Usuario;
import com.dozzer.repository.PersonaRepository;
import com.dozzer.repository.RolRepository;
import com.dozzer.repository.UsuarioRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.util.*;
import java.util.stream.Collectors;

// CONTROL VEHICULAR. El sistema calcula todo (semáforo, salud, vencimientos, servicio, sospechas, puntos y podio);
// el responsable solo hace su Pit Stop semanal y el administrador de flota solo decide en tarjetas.
// Bloque independiente de bienes: usa sus propias tablas (vehiculos, vehiculo_*).
@Service
@Transactional
public class VehiculoService {

    private static final Logger log = LoggerFactory.getLogger(VehiculoService.class);
    private static final ZoneId MX = ZoneId.of("America/Mexico_City");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<Long> HITOS = Set.of(30L, 7L, 1L, 0L);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UsuarioRepository usuarioRepository;
    @Autowired private PersonaRepository personaRepository;
    @Autowired private RolRepository rolRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private FotoStorageService fotoStorage;
    @Autowired private PushService push;

    // ===================== Quién es =====================

    private Usuario usuarioActual() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sesión no válida");
        return usuarioRepository.findByCorreoIgnoreCase(auth.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Usuario no encontrado"));
    }

    public boolean esAdminFlota() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()) || "VEHICULOS_ADMINISTRAR".equals(a.getAuthority()));
    }

    private boolean esAdminGeneral() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private void soloAdmin() {
        if (!esAdminFlota()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Solo el administrador de la flota");
    }

    private static Long idPersona(Usuario u) {
        return u.getPersona() != null ? u.getPersona().getIdPersona() : null;
    }

    private static String nombreDe(Usuario u) {
        return u.getPersona() != null && u.getPersona().getNombreCompleto() != null ? u.getPersona().getNombreCompleto() : u.getCorreo();
    }

    // Para la sesión larga: quien maneja un vehículo o administra la flota no debe estar entrando a cada rato
    @Transactional(readOnly = true)
    public boolean usaFlota(Usuario u) {
        try { return usaFlotaSinError(u); }
        catch (Exception e) { return false; }   // nunca debe impedir entrar
    }

    private boolean usaFlotaSinError(Usuario u) {
        if (u == null) return false;
        if (u.getRoles().stream().anyMatch(r -> "FLOTA".equalsIgnoreCase(r.getNombre()))) return true;
        Long p = idPersona(u);
        if (p == null) return false;
        Integer n = jdbc.queryForObject("select count(*) from vehiculos where activo and id_persona_responsable = ?", Integer.class, p);
        return n != null && n > 0;
    }

    // ===================== Perfil =====================

    @Transactional(readOnly = true)
    public Map<String, Object> perfil() {
        Usuario u = usuarioActual();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("admin", esAdminFlota());
        r.put("adminGeneral", esAdminGeneral());
        Long p = idPersona(u);
        List<Map<String, Object>> mios = p == null ? List.of()
                : jdbc.queryForList("select * from vehiculos where activo and id_persona_responsable = ? order by placas", p);
        LocalDate hoy = LocalDate.now(MX);
        List<Map<String, Object>> lista = new ArrayList<>();
        String sem = semana(LocalDateTime.now(MX));
        for (Map<String, Object> v : mios) {
            Map<String, Object> m = resumen(v, hoy, true);
            Integer n = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_vehiculo = ? and semana = ?", Integer.class, num(v.get("id_vehiculo")), sem);
            m.put("pit_semana", n != null && n > 0);
            expediente(m, num(v.get("id_vehiculo")), v, false);
            lista.add(m);
        }
        r.put("vehiculos", lista);
        r.put("prestados", p == null ? List.of() : jdbc.queryForList("select v.id_vehiculo, v.placas, v.marca, v.modelo, a.nombre, a.hasta from vehiculo_asignaciones a " +
                "join vehiculos v on v.id_vehiculo = a.id_vehiculo and v.activo where a.estado = 'ACTIVA' and a.id_persona_anterior = ? order by v.placas", p));
        r.put("yo", p == null ? null : marcador(p, hoy));
        r.put("nombre", nombreDe(u));
        r.put("sin_persona", p == null);
        return r;
    }

    // Cuenta sin persona (ej. la cuenta principal del administrador): se liga una sola vez para ver "Mi vehículo"
    // Si la persona ya tiene otra cuenta (p. ej. la que se creó con "Dar acceso" para su vehículo), un administrador
    // puede quedarse con ella (reemplazar=true): la otra cuenta se desliga; si no es de administrador, además se desactiva.
    @Transactional
    public Map<String, Object> ligarMiPersona(Long idPersona, boolean reemplazar) {
        Usuario u = usuarioActual();
        if (u.getPersona() != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Tu cuenta ya está ligada a " + u.getPersona().getNombreCompleto());
        if (idPersona == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige tu nombre");
        Persona p = personaRepository.findById(idPersona).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "La persona no existe"));
        List<Map<String, Object>> otras = jdbc.queryForList("select u.id_usuario, u.correo, " +
                "exists(select 1 from usuario_roles ur join roles r on r.id = ur.id_rol where ur.id_usuario = u.id_usuario and r.nombre = 'ADMIN') admin " +
                "from usuarios u where u.id_persona = ? and u.id_usuario <> ?", idPersona, u.getIdUsuario());
        if (!otras.isEmpty()) {
            String correos = otras.stream().map(o -> String.valueOf(o.get("correo"))).collect(Collectors.joining(", "));
            if (!reemplazar || !esAdminGeneral())
                throw new ResponseStatusException(HttpStatus.CONFLICT, p.getNombreCompleto() + " ya tiene otra cuenta en DOZZER (" + correos + ")");
            // Una cuenta de administrador solo se desliga del nombre (sigue funcionando); las demás se desactivan
            for (Map<String, Object> o : otras) {
                if (Boolean.TRUE.equals(o.get("admin")))
                    jdbc.update("update usuarios set id_persona = null where id_usuario = ?", num(o.get("id_usuario")));
                else
                    jdbc.update("update usuarios set id_persona = null, activo = false where id_usuario = ?", num(o.get("id_usuario")));
            }
        }
        u.setPersona(p);
        usuarioRepository.save(u);
        return perfil();
    }

    // ===================== Lista y ficha =====================

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listar() {
        soloAdmin();
        LocalDate hoy = LocalDate.now(MX);
        Map<Long, Map<String, Object>> ultimas = ultimasRevisiones();
        Map<Long, int[]> abiertos = conteoPendientes();
        Set<Long> conUsuario = personasConUsuario();
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map<String, Object> v : jdbc.queryForList("select * from vehiculos where activo order by sede_nombre, placas")) {
            Long id = num(v.get("id_vehiculo"));
            Map<String, Object> m = resumen(v, hoy, false, ultimas.get(id), abiertos.getOrDefault(id, new int[2]));
            m.put("codigo_qr", v.get("codigo_qr"));
            Long per = num(v.get("id_persona_responsable"));
            m.put("responsable_con_acceso", per != null && conUsuario.contains(per));
            r.add(m);
        }
        return r;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> ficha(Long id) {
        Map<String, Object> v = vehiculo(id);
        Usuario u = usuarioActual();
        boolean admin = esAdminFlota();
        if (!admin && !Objects.equals(num(v.get("id_persona_responsable")), idPersona(u))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Este vehículo no está a tu cargo");
        }
        LocalDate hoy = LocalDate.now(MX);
        Map<String, Object> r = resumen(v, hoy, true);
        r.put("pendientes", jdbc.queryForList("select * from vehiculo_pendientes where id_vehiculo = ? and estado in ('ABIERTO','EN_TALLER') order by fecha_creacion desc", id));
        expediente(r, id, v, admin);
        if (admin) {
            r.put("revisiones", ultimasRevisiones(id).stream().limit(12).map(this::revisionVista).toList());
            r.put("historial", jdbc.queryForList("select fecha, tipo, texto, quien from vehiculo_historial where id_vehiculo = ? order by fecha desc, id_evento desc limit 60", id));
            r.put("limpiezas", limpiezas(id));
            Long per = num(v.get("id_persona_responsable"));
            r.put("responsable_con_acceso", per != null && personasConUsuario().contains(per));
            r.put("responsable_correo", per == null ? null : personaRepository.findById(per).map(Persona::getCorreo).orElse(null));
        }
        return r;
    }

    private Map<String, Object> vehiculo(Long id) {
        List<Map<String, Object>> l = jdbc.queryForList("select * from vehiculos where id_vehiculo = ? and activo", id);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "El vehículo no existe o se dio de baja");
        return l.get(0);
    }

    private Map<String, Object> resumen(Map<String, Object> v, LocalDate hoy, boolean completo) {
        Long id = num(v.get("id_vehiculo"));
        return resumen(v, hoy, completo, ultimasRevisiones(id).stream().findFirst().orElse(null), conteoPendientes().getOrDefault(id, new int[2]));
    }

    // Cada punto que se le quita a la salud queda escrito, para que se vea de dónde sale el %
    private static int menos(List<Map<String, Object>> desglose, int puntos, String motivo) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("puntos", puntos);
        d.put("motivo", motivo);
        desglose.add(d);
        return puntos;
    }

    // Semáforo y salud calculados (nadie los captura)
    private Map<String, Object> resumen(Map<String, Object> v, LocalDate hoy, boolean completo, Map<String, Object> ultima, int[] pend) {
        int abiertos = pend[0], graves = pend[1];
        List<Map<String, Object>> desglose = new ArrayList<>();
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : List.of("id_vehiculo", "consecutivo", "marca", "modelo", "anio", "color", "placas", "numero_serie", "tarjeta_circulacion",
                "numero_economico", "estado", "id_sede", "sede_nombre", "id_persona_responsable", "responsable_nombre", "poliza_numero", "aseguradora",
                "poliza_inicio", "poliza_vigencia", "tenencia_anio", "holograma", "verifica_sem1", "verifica_sem2", "proxima_verificacion",
                "km_actual", "km_fecha", "servicio_km", "servicio_fecha", "servicio_cada_km", "servicio_cada_meses", "notas",
                "etiqueta_impresa", "etiqueta_fecha", "etiqueta_quien")) m.put(k, v.get(k));
        if (completo) m.put("codigo_qr", v.get("codigo_qr"));
        List<Map<String, Object>> items = new ArrayList<>();
        int salud = 100;

        // Seguro
        LocalDate vig = fecha(v.get("poliza_vigencia"));
        if (vig == null) { items.add(item("poliza", "Seguro", "rojo", "Sin póliza registrada")); salud -= menos(desglose, 30, "Sin seguro registrado"); }
        else {
            long d = ChronoUnit.DAYS.between(hoy, vig);
            if (d < 0) { items.add(item("poliza", "Seguro", "rojo", "Venció hace " + dias(-d))); salud -= menos(desglose, 30, "Seguro vencido"); }
            else if (d <= 30) { items.add(item("poliza", "Seguro", "ambar", d == 0 ? "Vence hoy" : "Vence en " + dias(d))); salud -= menos(desglose, 5, "El seguro vence pronto"); }
            else items.add(item("poliza", "Seguro", "verde", "Vigente hasta " + texto(vig)));
        }
        // Verificación
        LocalDate ver = fecha(v.get("proxima_verificacion"));
        if (ver == null) items.add(item("verificacion", "Verificación", "gris", "Sin fecha de próxima verificación"));
        else {
            long d = ChronoUnit.DAYS.between(hoy, ver);
            if (d < 0) { items.add(item("verificacion", "Verificación", "rojo", "Atrasada " + dias(-d))); salud -= menos(desglose, 20, "Verificación atrasada"); }
            else if (d <= 30) { items.add(item("verificacion", "Verificación", "ambar", "Toca en " + dias(d))); salud -= menos(desglose, 5, "Verificación próxima"); }
            else items.add(item("verificacion", "Verificación", "verde", "Próxima: " + texto(ver)));
        }
        // Tenencia (se paga en el primer trimestre)
        Integer ten = entero(v.get("tenencia_anio"));
        if (ten == null) items.add(item("tenencia", "Tenencia", "gris", "Sin registro de pago"));
        else if (ten >= hoy.getYear()) items.add(item("tenencia", "Tenencia", "verde", "Pagada " + ten));
        else if (hoy.getMonthValue() > 3) { items.add(item("tenencia", "Tenencia", "rojo", "Falta pagar " + hoy.getYear())); salud -= menos(desglose, 10, "Tenencia " + hoy.getYear() + " sin pagar"); }
        else items.add(item("tenencia", "Tenencia", "ambar", "Pagar " + hoy.getYear() + " antes del 31 de marzo"));
        // Servicio (por kilometraje o por tiempo, lo que llegue primero)
        Map<String, Object> srv = servicio(v, hoy);
        String eSrv = String.valueOf(srv.get("estado"));
        items.add(item("servicio", "Servicio", eSrv, String.valueOf(srv.get("texto"))));
        if ("rojo".equals(eSrv)) salud -= menos(desglose, 20, "Servicio vencido"); else if ("ambar".equals(eSrv)) salud -= menos(desglose, 5, "Servicio próximo");
        m.put("servicio", srv);
        // Reporte semanal
        if (ultima == null) items.add(item("reporte", "Pit Stop", "gris", "Todavía no hay reportes"));
        else {
            LocalDateTime f = fechaHora(ultima.get("fecha"));
            long d = f == null ? 999 : ChronoUnit.DAYS.between(f.toLocalDate(), hoy);
            String et = d == 0 ? "hoy" : d == 1 ? "ayer" : "hace " + dias(d);
            if (d > 14) { items.add(item("reporte", "Pit Stop", "ambar", "Último reporte " + et)); salud -= menos(desglose, 10, "Más de 2 semanas sin Pit Stop"); }
            else items.add(item("reporte", "Pit Stop", "verde", "Último reporte " + et));
            m.put("ultima_revision", ultima.get("fecha"));
        }
        // Problemas abiertos
        // Un problema grave (frenos, testigo rojo, llanta en mal estado…) pesa 3 veces más que uno leve
        if (abiertos > 0) {
            int leves = Math.max(0, abiertos - graves);
            items.add(item("problemas", "Pendientes", graves > 0 ? "rojo" : "ambar", abiertos + (abiertos == 1 ? " problema por atender" : " problemas por atender")
                    + (graves > 0 ? " (" + graves + (graves == 1 ? " grave)" : " graves)") : "")));
            int quita = Math.min(45, 15 * graves + 5 * leves);
            salud -= menos(desglose, quita, (graves > 0 ? graves + (graves == 1 ? " grave" : " graves") : "") + (graves > 0 && leves > 0 ? " y " : "")
                    + (leves > 0 ? leves + (leves == 1 ? " leve" : " leves") : "") + " por atender");
        }

        String semaforo = items.stream().anyMatch(i -> "rojo".equals(i.get("estado"))) ? "rojo"
                : items.stream().anyMatch(i -> "ambar".equals(i.get("estado"))) ? "ambar" : "verde";
        m.put("items", items);
        m.put("semaforo", semaforo);
        m.put("salud", Math.max(0, Math.min(100, salud)));
        m.put("pendientes_abiertos", abiertos);
        m.put("pendientes_graves", graves);
        m.put("desglose", desglose);
        return m;
    }

    private Map<String, Object> servicio(Map<String, Object> v, LocalDate hoy) {
        Map<String, Object> r = new LinkedHashMap<>();
        Integer km = entero(v.get("km_actual")), skm = entero(v.get("servicio_km"));
        int cadaKm = Optional.ofNullable(entero(v.get("servicio_cada_km"))).orElse(10000);
        int cadaMeses = Optional.ofNullable(entero(v.get("servicio_cada_meses"))).orElse(6);
        LocalDate sf = fecha(v.get("servicio_fecha"));
        Integer restanKm = km != null && skm != null ? skm + cadaKm - km : null;
        Long restanDias = sf != null ? ChronoUnit.DAYS.between(hoy, sf.plusMonths(cadaMeses)) : null;
        // Si el taller (o el Formato Vehicular) dejó escrito cuándo y a qué km toca el siguiente, eso manda
        List<Map<String, Object>> af = jdbc.queryForList("select km_proximo, fecha_proxima from vehiculo_mantenimientos where id_vehiculo = ? and tipo = 'AFINACION' " +
                "order by fecha desc nulls last, id_mantenimiento desc limit 1", num(v.get("id_vehiculo")));
        if (!af.isEmpty()) {
            LocalDate fp = fecha(af.get(0).get("fecha_proxima"));
            Integer kp = entero(af.get(0).get("km_proximo"));
            if (fp != null) restanDias = ChronoUnit.DAYS.between(hoy, fp);
            if (kp != null && km != null) restanKm = kp - km;
        }
        Integer porSemana = kmPorSemana(num(v.get("id_vehiculo")));
        r.put("restan_km", restanKm);
        r.put("restan_dias", restanDias);
        r.put("km_semana", porSemana);
        if (restanKm == null && restanDias == null) {
            r.put("estado", "gris");
            r.put("texto", "Sin registro del último servicio");
            return r;
        }
        // Predicción: con lo que recorre cada semana, cuándo le toca
        Long semanas = restanKm != null && porSemana != null && porSemana > 0 ? (long) Math.ceil(Math.max(0, restanKm) / (double) porSemana) : null;
        r.put("semanas", semanas);
        boolean vencido = (restanKm != null && restanKm <= 0) || (restanDias != null && restanDias < 0);
        boolean pronto = (restanKm != null && restanKm <= 1000) || (restanDias != null && restanDias <= 30) || (semanas != null && semanas <= 3);
        if (vencido) { r.put("estado", "rojo"); r.put("texto", restanKm != null && restanKm <= 0 ? "Pasado por " + fmt(-restanKm) + " km" : "Le tocaba hace " + dias(-restanDias)); }
        else if (pronto) {
            r.put("estado", "ambar");
            r.put("texto", semanas != null ? "Le toca en ~" + semanas + (semanas == 1 ? " semana" : " semanas") : restanKm != null ? "Le toca en " + fmt(restanKm) + " km" : "Le toca en " + dias(restanDias));
        } else {
            r.put("estado", "verde");
            r.put("texto", restanKm != null ? "Faltan " + fmt(restanKm) + " km" + (semanas != null ? " (~" + semanas + " semanas)" : "") : "Le toca en " + dias(restanDias));
        }
        return r;
    }

    private static Map<String, Object> item(String clave, String nombre, String estado, String texto) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("clave", clave); m.put("nombre", nombre); m.put("estado", estado); m.put("texto", texto);
        return m;
    }

    private Map<Long, Map<String, Object>> ultimasRevisiones() {
        Map<Long, Map<String, Object>> r = new HashMap<>();
        for (Map<String, Object> x : jdbc.queryForList("select distinct on (id_vehiculo) id_vehiculo, fecha, km from vehiculo_revisiones order by id_vehiculo, fecha desc")) {
            r.put(num(x.get("id_vehiculo")), x);
        }
        return r;
    }

    private List<Map<String, Object>> ultimasRevisiones(Long id) {
        return jdbc.queryForList("select * from vehiculo_revisiones where id_vehiculo = ? order by fecha desc limit 40", id);
    }

    // {abiertos, graves} por vehículo
    private Map<Long, int[]> conteoPendientes() {
        Map<Long, int[]> r = new HashMap<>();
        jdbc.query("select id_vehiculo, count(*) n, count(*) filter (where tipo = 'PROBLEMA_GRAVE') g from vehiculo_pendientes where estado in ('ABIERTO','EN_TALLER') group by id_vehiculo",
                rs -> { r.put(rs.getLong(1), new int[]{rs.getInt(2), rs.getInt(3)}); });
        return r;
    }

    private Set<Long> personasConUsuario() {
        return new HashSet<>(jdbc.queryForList("select id_persona from usuarios where id_persona is not null and activo", Long.class));
    }

    private Integer kmPorSemana(Long idVehiculo) {
        List<Map<String, Object>> l = jdbc.queryForList("select fecha, km from vehiculo_revisiones where id_vehiculo = ? order by fecha desc limit 8", idVehiculo);
        if (l.size() < 2) return null;
        LocalDateTime a = fechaHora(l.get(l.size() - 1).get("fecha")), b = fechaHora(l.get(0).get("fecha"));
        Integer ka = entero(l.get(l.size() - 1).get("km")), kb = entero(l.get(0).get("km"));
        if (a == null || b == null || ka == null || kb == null) return null;
        double semanas = Math.max(1, ChronoUnit.HOURS.between(a, b) / (24.0 * 7));
        return (int) Math.round(Math.max(0, kb - ka) / semanas);
    }

    private Map<String, Object> revisionVista(Map<String, Object> x) {
        Map<String, Object> m = new LinkedHashMap<>(x);
        m.remove("datos");
        try { m.put("detalle", x.get("datos") == null ? null : JSON.readValue(String.valueOf(x.get("datos")), Map.class)); } catch (Exception e) { m.put("detalle", null); }
        Object k = x.get("foto_key");
        m.put("foto_url", k == null ? null : fotoStorage.urlGrande(String.valueOf(k)));
        m.remove("foto_key");
        return m;
    }

    // ===================== Alta, edición y baja =====================

    public Map<String, Object> guardar(Long id, Map<String, Object> d) {
        soloAdmin();
        if (d == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Faltan datos");
        String placas = placa(txt(d.get("placas")));
        if (placas == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Escribe las placas");
        Integer otro = jdbc.queryForObject("select count(*) from vehiculos where upper(placas) = ? and id_vehiculo <> ?", Integer.class, placas, id == null ? -1 : id);
        if (otro != null && otro > 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Ya existe un vehículo con las placas " + placas);
        Long idPersona = largo(d.get("id_persona_responsable"));
        String respNombre = txt(d.get("responsable_nombre"));
        if (idPersona != null) respNombre = personaRepository.findById(idPersona).map(Persona::getNombreCompleto)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "La persona no existe"));
        Long idSede = largo(d.get("id_sede"));
        String sedeNombre = txt(d.get("sede_nombre"));
        if (idSede != null) sedeNombre = jdbc.queryForList("select nombre_sede from cat_sedes where id_sede = ?", String.class, idSede).stream().findFirst().orElse(sedeNombre);
        Object[] vals = {
                corto(txt(d.get("consecutivo")), 30), corto(txt(d.get("marca")), 60), corto(txt(d.get("modelo")), 80), entero(d.get("anio")),
                corto(txt(d.get("color")), 40), placas, corto(txt(d.get("numero_serie")), 40), corto(txt(d.get("tarjeta_circulacion")), 40),
                economico(txt(d.get("numero_economico"))), corto(txt(d.get("estado")), 80), idSede, corto(sedeNombre, 150), idPersona, corto(respNombre, 180),
                corto(txt(d.get("poliza_numero")), 60), corto(txt(d.get("aseguradora")), 80), sqlFecha(d.get("poliza_inicio")), sqlFecha(d.get("poliza_vigencia")),
                entero(d.get("tenencia_anio")), corto(txt(d.get("holograma")), 20), corto(txt(d.get("verifica_sem1")), 20), corto(txt(d.get("verifica_sem2")), 20),
                sqlFecha(d.get("proxima_verificacion")), Optional.ofNullable(entero(d.get("servicio_cada_km"))).orElse(10000),
                Optional.ofNullable(entero(d.get("servicio_cada_meses"))).orElse(6), corto(txt(d.get("notas")), 500)
        };
        String quien = nombreDe(usuarioActual());
        if (id == null) {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(c -> {
                PreparedStatement ps = c.prepareStatement("insert into vehiculos (consecutivo, marca, modelo, anio, color, placas, numero_serie, tarjeta_circulacion, numero_economico, estado, id_sede, sede_nombre, " +
                        "id_persona_responsable, responsable_nombre, poliza_numero, aseguradora, poliza_inicio, poliza_vigencia, tenencia_anio, holograma, verifica_sem1, verifica_sem2, proxima_verificacion, " +
                        "servicio_cada_km, servicio_cada_meses, notas, codigo_qr, activo, fecha_creacion) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,true,?)", new String[]{"id_vehiculo"});
                for (int i = 0; i < vals.length; i++) ps.setObject(i + 1, vals[i]);
                ps.setString(vals.length + 1, UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase());
                ps.setTimestamp(vals.length + 2, ahora());
                return ps;
            }, kh);
            Long nuevo = kh.getKey().longValue();
            evento(nuevo, "ALTA", "Se registró el vehículo", quien);
            return ficha(nuevo);
        }
        Map<String, Object> antes = vehiculo(id);
        List<Object> args = new ArrayList<>(Arrays.asList(vals));
        args.add(ahora());
        args.add(id);
        jdbc.update("update vehiculos set consecutivo=?, marca=?, modelo=?, anio=?, color=?, placas=?, numero_serie=?, tarjeta_circulacion=?, numero_economico=?, estado=?, id_sede=?, sede_nombre=?, " +
                "id_persona_responsable=?, responsable_nombre=?, poliza_numero=?, aseguradora=?, poliza_inicio=?, poliza_vigencia=?, tenencia_anio=?, holograma=?, verifica_sem1=?, verifica_sem2=?, " +
                "proxima_verificacion=?, servicio_cada_km=?, servicio_cada_meses=?, notas=?, fecha_actualizacion=? where id_vehiculo=?", args.toArray());
        if (!Objects.equals(num(antes.get("id_persona_responsable")), idPersona) || !Objects.equals(antes.get("responsable_nombre"), respNombre)) {
            cerrarAsignaciones(id);
            evento(id, "RESPONSABLE", "Nuevo responsable: " + (respNombre == null ? "nadie" : respNombre), quien);
        }
        evento(id, "EDICION", "Se actualizaron los datos generales", quien);
        return ficha(id);
    }

    public Map<String, Object> darDeBaja(Long id, String motivo) {
        soloAdmin();
        vehiculo(id);
        jdbc.update("update vehiculos set activo = false, fecha_actualizacion = ? where id_vehiculo = ?", ahora(), id);
        evento(id, "BAJA", "Se dio de baja el vehículo" + (motivo != null && !motivo.isBlank() ? ": " + corto(motivo.trim(), 300) : ""), nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    // Asignar responsable desde la ficha (lo más común), sin reescribir todo
    public Map<String, Object> asignarResponsable(Long id, Long idPersona) {
        soloAdmin();
        vehiculo(id);
        String nombre = null;
        if (idPersona != null) nombre = personaRepository.findById(idPersona).map(Persona::getNombreCompleto)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "La persona no existe"));
        jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = coalesce(?, responsable_nombre), fecha_actualizacion = ? where id_vehiculo = ?",
                idPersona, nombre, ahora(), id);
        cerrarAsignaciones(id);
        evento(id, "RESPONSABLE", "Nuevo responsable: " + (nombre == null ? "nadie" : nombre), nombreDe(usuarioActual()));
        return ficha(id);
    }

    // ===================== Ligar responsables escritos como texto =====================

    // Vehículos con nombre de responsable pero sin persona del catálogo: propone a quién ligar cada uno
    @Transactional(readOnly = true)
    public List<Map<String, Object>> sugerenciasResponsables() {
        soloAdmin();
        List<Persona> personas = personaRepository.findAll().stream().filter(p -> !Boolean.FALSE.equals(p.getEstatus()) && p.getNombreCompleto() != null).toList();
        List<Map<String, Object>> vehs = jdbc.queryForList("select id_vehiculo, placas, marca, modelo, responsable_nombre from vehiculos " +
                "where activo and id_persona_responsable is null and responsable_nombre is not null and trim(responsable_nombre) <> '' order by responsable_nombre, placas");
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map<String, Object> v : vehs) {
            String nombre = String.valueOf(v.get("responsable_nombre"));
            List<Map<String, Object>> cands = new ArrayList<>();
            for (Persona p : personas) {
                double s = parecido(nombre, p.getNombreCompleto());
                if (s < 0.5) continue;
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("id_persona", p.getIdPersona());
                c.put("nombre", p.getNombreCompleto());
                c.put("parecido", Math.round(s * 100));
                cands.add(c);
            }
            cands.sort((a, b) -> Long.compare((Long) b.get("parecido"), (Long) a.get("parecido")));
            if (cands.size() > 4) cands = new ArrayList<>(cands.subList(0, 4));
            Map<String, Object> m = new LinkedHashMap<>(v);
            m.put("candidatos", cands);
            // Se propone solo si el mejor es claro: muy parecido y sin otro casi igual de cerca
            boolean claro = !cands.isEmpty() && (Long) cands.get(0).get("parecido") >= 75
                    && (cands.size() == 1 || (Long) cands.get(0).get("parecido") - (Long) cands.get(1).get("parecido") >= 15);
            m.put("propuesta", claro ? cands.get(0).get("id_persona") : null);
            r.add(m);
        }
        return r;
    }

    // Liga varios de una vez (lo que el administrador confirmó). Cada vehículo se guarda por separado:
    // si uno falla, los demás quedan ligados y se informa cuál falló y por qué.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public Map<String, Object> ligarResponsables(List<Map<String, Object>> pares) {
        soloAdmin();
        String quien = nombreDe(usuarioActual());
        int n = 0;
        List<String> fallas = new ArrayList<>();
        for (Map<String, Object> par : pares) {
            Long id = num(par.get("id_vehiculo")), per = num(par.get("id_persona"));
            if (id == null || per == null) continue;
            try {
                String nombre = personaRepository.findById(per).map(Persona::getNombreCompleto)
                        .orElseThrow(() -> new IllegalArgumentException("la persona ya no existe"));
                int filas = jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = ?, fecha_actualizacion = ? where id_vehiculo = ? and activo",
                        per, nombre, ahora(), id);
                if (filas == 0) throw new IllegalArgumentException("el vehículo no existe o se dio de baja");
                evento(id, "RESPONSABLE", "Nuevo responsable: " + nombre, quien);
                n++;
            } catch (Exception e) {
                log.error("No se pudo ligar el vehículo {} a la persona {}", id, per, e);
                fallas.add("Vehículo " + id + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : corto(e.getMessage(), 200)));
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ligados", n);
        r.put("fallas", fallas);
        return r;
    }

    // Qué tanto se parecen dos nombres (0 a 1): palabras iguales sin importar orden ni acentos, tolerando una letra de diferencia
    private static double parecido(String a, String b) {
        List<String> x = Arrays.stream(norm(a).split(" ")).filter(s -> s.length() > 1).toList();
        List<String> y = new ArrayList<>(Arrays.stream(norm(b).split(" ")).filter(s -> s.length() > 1).toList());
        if (x.isEmpty() || y.isEmpty()) return 0;
        int total = Math.max(x.size(), y.size());
        double iguales = 0;
        for (String w : x) {
            String mejor = null; double pts = 0;
            for (String z : y) {
                double p = w.equals(z) ? 1 : (w.length() >= 4 && z.length() >= 4 && distancia(w, z) <= 1) ? 0.85 : 0;
                if (p > pts) { pts = p; mejor = z; }
            }
            if (mejor != null) { iguales += pts; y.remove(mejor); }
        }
        return iguales / total;
    }

    private static int distancia(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++)
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }

    // ===================== Importar el Excel (una vez) =====================

    public Map<String, Object> importar(List<Map<String, Object>> filas) {
        soloAdmin();
        if (filas == null || filas.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El archivo no trae vehículos");
        if (filas.size() > 1000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Demasiadas filas");
        String quien = nombreDe(usuarioActual());
        // Personas y sedes para ligar por nombre (sin importar el orden de nombre y apellidos)
        Map<String, List<Persona>> porNombre = new HashMap<>();
        for (Persona p : personaRepository.findAll()) {
            if (Boolean.FALSE.equals(p.getEstatus())) continue;
            porNombre.computeIfAbsent(firma(p.getNombreCompleto()), k -> new ArrayList<>()).add(p);
        }
        List<Map<String, Object>> sedes = jdbc.queryForList("select id_sede, nombre_sede from cat_sedes");
        int creados = 0, actualizados = 0;
        List<String> sinResponsable = new ArrayList<>(), sinSede = new ArrayList<>(), errores = new ArrayList<>();
        int anio = LocalDate.now(MX).getYear();
        for (Map<String, Object> f : filas) {
            String placas = placa(txt(f.get("placas")));
            if (placas == null) { errores.add("Fila sin placas: " + Optional.ofNullable(txt(f.get("modelo"))).orElse("?")); continue; }
            try {
                Map<String, Object> d = new HashMap<>(f);
                d.put("placas", placas);
                String resp = txt(f.get("responsable"));
                List<Persona> cand = resp == null ? List.of() : porNombre.getOrDefault(firma(resp), List.of());
                if (cand.size() == 1) d.put("id_persona_responsable", cand.get(0).getIdPersona());
                else if (resp != null) sinResponsable.add(placas + " · " + resp);
                d.put("responsable_nombre", resp);
                String sede = txt(f.get("sede"));
                Long idSede = null;
                if (sede != null) {
                    String ns = norm(sede);
                    for (Map<String, Object> s : sedes) if (norm(String.valueOf(s.get("nombre_sede"))).equals(ns)) idSede = num(s.get("id_sede"));
                    if (idSede == null) for (Map<String, Object> s : sedes) {
                        String n = norm(String.valueOf(s.get("nombre_sede")));
                        if (!n.isEmpty() && (n.contains(ns) || ns.contains(n))) { idSede = num(s.get("id_sede")); break; }
                    }
                    if (idSede == null) sinSede.add(placas + " · " + sede);
                }
                d.put("id_sede", idSede);
                d.put("sede_nombre", sede);
                String ten = txt(f.get("tenencia"));
                if (ten != null && norm(ten).startsWith("PAGAD")) d.put("tenencia_anio", anio);
                else if (ten != null && ten.matches("\\d{4}")) d.put("tenencia_anio", Integer.parseInt(ten));
                List<Long> existe = jdbc.queryForList("select id_vehiculo from vehiculos where upper(placas) = ?", Long.class, placas);
                if (existe.isEmpty()) {
                    Map<String, Object> creado = guardarSinPermiso(null, d, quien);
                    if (creado != null) creados++;
                } else {
                    jdbc.update("update vehiculos set activo = true where id_vehiculo = ?", existe.get(0));
                    guardarSinPermiso(existe.get(0), d, quien);
                    actualizados++;
                }
            } catch (ResponseStatusException e) {
                errores.add(placas + ": " + e.getReason());
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("creados", creados);
        r.put("actualizados", actualizados);
        r.put("sinResponsable", sinResponsable);
        r.put("sinSede", sinSede);
        r.put("errores", errores);
        return r;
    }

    private Map<String, Object> guardarSinPermiso(Long id, Map<String, Object> d, String quien) {
        // Mismas reglas que guardar(): la importación solo la hace el administrador (ya validado arriba)
        return guardar(id, d);
    }

    // ===================== Decisiones (tarjetas para el administrador de flota) =====================

    @Transactional(readOnly = true)
    public Map<String, Object> decisiones() {
        soloAdmin();
        LocalDate hoy = LocalDate.now(MX);
        Set<String> pospuestos = new HashSet<>();
        jdbc.query("select id_vehiculo, clave from vehiculo_pospuestos where hasta >= ?", rs -> { pospuestos.add(rs.getLong(1) + "|" + rs.getString(2)); }, java.sql.Date.valueOf(hoy));
        List<Map<String, Object>> vs = jdbc.queryForList("select * from vehiculos where activo order by placas");
        Map<Long, Map<String, Object>> porId = new HashMap<>();
        for (Map<String, Object> v : vs) porId.put(num(v.get("id_vehiculo")), v);
        Map<Long, Map<String, Object>> ultimas = ultimasRevisiones();
        Set<Long> conUsuario = personasConUsuario();
        List<Map<String, Object>> tarjetas = new ArrayList<>();
        int enOrden = 0;
        List<Long> sinAcceso = new ArrayList<>(), sinResponsable = new ArrayList<>();

        for (Map<String, Object> v : vs) {
            Long id = num(v.get("id_vehiculo"));
            int antes = tarjetas.size();
            LocalDate vig = fecha(v.get("poliza_vigencia"));
            if (!pospuestos.contains(id + "|poliza")) {
                if (vig == null) tarjetas.add(tarjeta("poliza", "rojo", v, "No tiene póliza de seguro registrada", "Registra la póliza para saber cuándo vence.", null,
                        accion("poliza", "Registrar póliza", true), accion("posponer", "Después", false)));
                else {
                    long d = ChronoUnit.DAYS.between(hoy, vig);
                    if (d < 0) tarjetas.add(tarjeta("poliza", "rojo", v, "Seguro vencido hace " + dias(-d), corto(Objects.toString(v.get("aseguradora"), ""), 80), null,
                            accion("poliza", "Ya lo renové", true), accion("posponer", "Recordar después", false)));
                    else if (d <= 15) tarjetas.add(tarjeta("poliza", "ambar", v, d == 0 ? "El seguro vence hoy" : "El seguro vence en " + dias(d), corto(Objects.toString(v.get("aseguradora"), ""), 80), null,
                            accion("poliza", "Ya lo renové", true), accion("posponer", "Recordar después", false)));
                }
            }
            LocalDate ver = fecha(v.get("proxima_verificacion"));
            if (ver != null && !pospuestos.contains(id + "|verificacion")) {
                long d = ChronoUnit.DAYS.between(hoy, ver);
                if (d < 0) tarjetas.add(tarjeta("verificacion", "rojo", v, "Verificación atrasada " + dias(-d), "Holograma " + Objects.toString(v.get("holograma"), "—"), null,
                        accion("verificacion", "Ya se verificó", true), accion("posponer", "Recordar después", false)));
                else if (d <= 15) tarjetas.add(tarjeta("verificacion", "ambar", v, "Le toca verificar en " + dias(d), "Meses: " + Objects.toString(v.get("verifica_sem1"), "") + " / " + Objects.toString(v.get("verifica_sem2"), ""), null,
                        accion("verificacion", "Ya se verificó", true), accion("posponer", "Recordar después", false)));
            }
            Integer ten = entero(v.get("tenencia_anio"));
            if (ten != null && ten < hoy.getYear() && !pospuestos.contains(id + "|tenencia")) {
                tarjetas.add(tarjeta("tenencia", hoy.getMonthValue() > 3 ? "rojo" : "ambar", v, "Tenencia " + hoy.getYear() + " sin pagar", "Se paga en el primer trimestre del año.", null,
                        accion("tenencia", "Ya se pagó", true), accion("posponer", "Recordar después", false)));
            }
            Map<String, Object> srv = servicio(v, hoy);
            boolean enTaller = jdbc.queryForObject("select count(*) from vehiculo_pendientes where id_vehiculo = ? and estado = 'EN_TALLER'", Integer.class, id) > 0;
            if (!enTaller && ("rojo".equals(srv.get("estado")) || ("ambar".equals(srv.get("estado")) && srv.get("semanas") != null && ((Number) srv.get("semanas")).longValue() <= 2))
                    && !pospuestos.contains(id + "|servicio")) {
                tarjetas.add(tarjeta("servicio", String.valueOf(srv.get("estado")), v, "rojo".equals(srv.get("estado")) ? "Servicio vencido" : "Pronto le toca servicio",
                        String.valueOf(srv.get("texto")), null, accion("taller", "Mandar al taller", true), accion("servicio_hecho", "Ya se hizo", false)));
            }
            // Mismo problema varias veces: posible falla de fondo
            if (!pospuestos.contains(id + "|fuga")) {
                int bajos = 0;
                for (String dat : jdbc.queryForList("select datos from vehiculo_revisiones where id_vehiculo = ? and fecha >= ?", String.class, id, Timestamp.valueOf(LocalDateTime.now(MX).minusDays(60)))) {
                    if (leer(dat).get("niveles") instanceof Map<?, ?> nv) { Integer a = entero(nv.get("aceite")); if (a != null && a < 35) bajos++; }
                }
                Integer abierto = jdbc.queryForObject("select count(*) from vehiculo_pendientes where id_vehiculo = ? and estado in ('ABIERTO','EN_TALLER') and (titulo like 'Posible fuga%' or titulo like 'Aceite%')", Integer.class, id);
                if (bajos >= 3 && (abierto == null || abierto == 0)) {
                    tarjetas.add(tarjeta("fuga", "rojo", v, "Aceite bajo " + bajos + " veces en 2 meses", "Puede haber una fuga. Conviene revisarlo.", null,
                            accion("taller", "Mandar al taller", true), accion("posponer", "No es nada", false)));
                }
            }
            // Responsable sin reportar 2 semanas o más
            Map<String, Object> u = ultimas.get(id);
            Long per = num(v.get("id_persona_responsable"));
            if (per != null && conUsuario.contains(per) && !pospuestos.contains(id + "|reporte")) {
                LocalDateTime f = u == null ? null : fechaHora(u.get("fecha"));
                long d = f == null ? 999 : ChronoUnit.DAYS.between(f.toLocalDate(), hoy);
                // Solo si ya reportaba y dejó de hacerlo (a quien nunca ha reportado le llega el recordatorio de los lunes)
                if (f != null && d >= 14) tarjetas.add(tarjeta("reporte", "ambar", v, "Sin Pit Stop desde hace " + dias(d),
                        Objects.toString(v.get("responsable_nombre"), ""), null, accion("recordar", "Recordarle", true), accion("posponer", "Después", false)));
            }
            if (per == null) sinResponsable.add(id);
            else if (!conUsuario.contains(per)) sinAcceso.add(id);
            if (tarjetas.size() == antes) enOrden++;
        }
        // Problemas reportados y vehículos en taller
        for (Map<String, Object> p : jdbc.queryForList("select * from vehiculo_pendientes where estado in ('ABIERTO','EN_TALLER') order by fecha_creacion")) {
            Map<String, Object> v = porId.get(num(p.get("id_vehiculo")));
            if (v == null) continue;
            if ("EN_TALLER".equals(p.get("estado"))) {
                tarjetas.add(tarjeta("en_taller", "azul", v, "En taller: " + p.get("titulo"), "Desde " + texto(fechaHora(p.get("fecha_actualizacion") != null ? p.get("fecha_actualizacion") : p.get("fecha_creacion")).toLocalDate()), p,
                        accion("listo", "Ya quedó", true)));
            } else {
                tarjetas.add(tarjeta("problema", "PROBLEMA_GRAVE".equals(p.get("tipo")) ? "rojo" : "ambar", v, String.valueOf(p.get("titulo")),
                        "Reportó " + Objects.toString(v.get("responsable_nombre"), "el responsable") + " · " + texto(fechaHora(p.get("fecha_creacion")).toLocalDate()), p,
                        accion("taller", "Mandar al taller", true), accion("descartar", "No es nada", false)));
            }
        }
        // Alguien escaneó el QR y dice que ahora trae el vehículo
        for (Map<String, Object> s : jdbc.queryForList("select id_asignacion, id_vehiculo, nombre, motivo, desde from vehiculo_asignaciones where estado = 'SOLICITADA' order by desde")) {
            Map<String, Object> v = porId.get(num(s.get("id_vehiculo")));
            if (v == null) continue;
            Map<String, Object> t = tarjeta("solicitud", "azul", v, s.get("nombre") + " dice que ahora trae este vehículo",
                    (s.get("motivo") != null ? s.get("motivo") + " · " : "") + "Responsable actual: " + Objects.toString(v.get("responsable_nombre"), "nadie"), null,
                    accion("asig_si", "Sí, ahora es suyo", true), accion("asig_no", "No", false));
            t.put("idAsignacion", s.get("id_asignacion"));
            tarjetas.add(t);
        }
        // Licencias y papeles con vigencia vencida o por vencer
        for (Map<String, Object> d : jdbc.queryForList("select id_vehiculo, tipo, vigencia from vehiculo_documentos where vigencia is not null and vigencia <= ?",
                java.sql.Date.valueOf(hoy.plusDays(15)))) {
            Map<String, Object> v = porId.get(num(d.get("id_vehiculo")));
            LocalDate vig = fecha(d.get("vigencia"));
            if (v == null || vig == null || pospuestos.contains(num(d.get("id_vehiculo")) + "|doc")) continue;
            long dd = ChronoUnit.DAYS.between(hoy, vig);
            String n = nombreDoc(String.valueOf(d.get("tipo")));
            tarjetas.add(tarjeta("doc", dd < 0 ? "rojo" : "ambar", v, (n.substring(0, 1).toUpperCase() + n.substring(1)) + (dd < 0 ? " vencida hace " + dias(-dd) : dd == 0 ? " vence hoy" : " vence en " + dias(dd)),
                    "Sube la nueva en la ficha del vehículo.", null, accion("abrir", "Abrir ficha", true), accion("posponer", "Después", false)));
        }
        // Reportes sospechosos
        for (Map<String, Object> x : jdbc.queryForList("select r.id_revision, r.id_vehiculo, r.sospecha, r.fecha, r.quien, r.km, r.foto_key from vehiculo_revisiones r where r.calificacion = 'REVISAR' order by r.fecha")) {
            Map<String, Object> v = porId.get(num(x.get("id_vehiculo")));
            if (v == null) continue;
            Map<String, Object> t = tarjeta("sospecha", "ambar", v, "Pit Stop raro: " + x.get("sospecha"), Objects.toString(x.get("quien"), "") + " · " + fmt(entero(x.get("km"))) + " km", null,
                    accion("rev_ok", "Está bien", true), accion("rev_falsa", "Es falso", false));
            t.put("idRevision", x.get("id_revision"));
            tarjetas.add(t);
        }
        if (vs.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("tipo", "importar"); t.put("gravedad", "azul"); t.put("titulo", "Carga tu parque vehicular");
            t.put("detalle", "Sube el Excel de vehículos una sola vez. DOZZER revisa los errores antes de guardar.");
            t.put("acciones", List.of(accion("importar", "Subir Excel", true), accion("nuevo", "Agregar uno", false)));
            tarjetas.add(0, t);
        }
        if (!sinAcceso.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("tipo", "accesos"); t.put("gravedad", "azul");
            t.put("titulo", sinAcceso.size() + (sinAcceso.size() == 1 ? " responsable no puede entrar a DOZZER" : " responsables no pueden entrar a DOZZER"));
            t.put("detalle", "Dales acceso para que hagan su Pit Stop desde el celular.");
            t.put("ids", sinAcceso);
            t.put("acciones", List.of(accion("ver_accesos", "Dar accesos", true)));
            tarjetas.add(t);
        }
        if (!sinResponsable.isEmpty()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("tipo", "sin_responsable"); t.put("gravedad", "azul");
            t.put("titulo", sinResponsable.size() + (sinResponsable.size() == 1 ? " vehículo sin responsable ligado" : " vehículos sin responsable ligado"));
            t.put("detalle", "Elige quién lo trae para que pueda reportarlo.");
            t.put("ids", sinResponsable);
            t.put("acciones", List.of(accion("ver_sin_responsable", "Elegir responsables", true)));
            tarjetas.add(t);
        }
        // Lo más urgente primero
        Map<String, Integer> peso = Map.of("rojo", 0, "ambar", 1, "azul", 2);
        tarjetas.sort(Comparator.comparingInt(t -> peso.getOrDefault(String.valueOf(t.get("gravedad")), 3)));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("total", vs.size());
        r.put("enOrden", enOrden);
        r.put("tarjetas", tarjetas);
        return r;
    }

    @SafeVarargs
    private Map<String, Object> tarjeta(String tipo, String gravedad, Map<String, Object> v, String titulo, String detalle, Map<String, Object> pendiente, Map<String, Object>... acciones) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("tipo", tipo);
        t.put("gravedad", gravedad);
        t.put("idVehiculo", v.get("id_vehiculo"));
        t.put("vehiculo", (Objects.toString(v.get("marca"), "") + " " + Objects.toString(v.get("modelo"), "")).trim());
        t.put("placas", v.get("placas"));
        t.put("responsable", v.get("responsable_nombre"));
        t.put("titulo", titulo);
        t.put("detalle", detalle);
        if (pendiente != null) t.put("idPendiente", pendiente.get("id_pendiente"));
        t.put("acciones", Arrays.asList(acciones));
        return t;
    }

    private static Map<String, Object> accion(String id, String texto, boolean primaria) {
        return Map.of("id", id, "texto", texto, "primaria", primaria);
    }

    // ===================== Acciones del administrador =====================

    public Map<String, Object> renovarPoliza(Long id, Map<String, Object> d) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        java.sql.Date vig = sqlFecha(d.get("vigencia"));
        if (vig == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige hasta cuándo es válido el seguro");
        if (!vig.toLocalDate().isAfter(LocalDate.now(MX))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La nueva vigencia debe ser después de hoy");
        String numero = Optional.ofNullable(corto(txt(d.get("numero")), 60)).orElse(Objects.toString(v.get("poliza_numero"), null));
        String aseg = Optional.ofNullable(corto(txt(d.get("aseguradora")), 80)).orElse(Objects.toString(v.get("aseguradora"), null));
        jdbc.update("update vehiculos set poliza_inicio = ?, poliza_vigencia = ?, poliza_numero = ?, aseguradora = ?, fecha_actualizacion = ? where id_vehiculo = ?",
                java.sql.Date.valueOf(LocalDate.now(MX)), vig, numero, aseg, ahora(), id);
        quitarPospuesto(id, "poliza");
        evento(id, "SEGURO", "Seguro renovado hasta " + texto(vig.toLocalDate()) + (aseg != null ? " (" + aseg + ")" : ""), nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    public Map<String, Object> verificacionHecha(Long id, Map<String, Object> d) {
        soloAdmin();
        vehiculo(id);
        java.sql.Date prox = sqlFecha(d.get("proxima"));
        if (prox == null || !prox.toLocalDate().isAfter(LocalDate.now(MX))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige la fecha de la próxima verificación");
        String holo = corto(txt(d.get("holograma")), 20);
        jdbc.update("update vehiculos set proxima_verificacion = ?, holograma = coalesce(?, holograma), fecha_actualizacion = ? where id_vehiculo = ?", prox, holo, ahora(), id);
        quitarPospuesto(id, "verificacion");
        evento(id, "VERIFICACION", "Verificado. Próxima: " + texto(prox.toLocalDate()) + (holo != null ? " · holograma " + holo : ""), nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    public Map<String, Object> tenenciaPagada(Long id, Map<String, Object> d) {
        soloAdmin();
        vehiculo(id);
        int anio = Optional.ofNullable(entero(d == null ? null : d.get("anio"))).orElse(LocalDate.now(MX).getYear());
        jdbc.update("update vehiculos set tenencia_anio = ?, fecha_actualizacion = ? where id_vehiculo = ?", anio, ahora(), id);
        quitarPospuesto(id, "tenencia");
        evento(id, "TENENCIA", "Tenencia " + anio + " pagada", nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    // Servicio hecho: se registra el km y la fecha para calcular el siguiente
    public Map<String, Object> servicioHecho(Long id, Map<String, Object> d) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        Integer km = entero(d == null ? null : d.get("km"));
        if (km == null) km = entero(v.get("km_actual"));
        String trabajos = trabajos(d == null ? null : d.get("trabajos"));
        jdbc.update("update vehiculos set servicio_km = ?, servicio_fecha = ?, km_actual = greatest(coalesce(km_actual, 0), coalesce(?, 0)), fecha_actualizacion = ? where id_vehiculo = ?",
                km, java.sql.Date.valueOf(LocalDate.now(MX)), km, ahora(), id);
        quitarPospuesto(id, "servicio");
        mantDesdeTrabajos(id, trabajos != null ? trabajos : "Servicio", km, "Servicio", nombreDe(usuarioActual()));
        evento(id, "SERVICIO", "Servicio hecho" + (km != null ? " a los " + fmt(km) + " km" : "") + (trabajos != null ? ": " + trabajos : ""), nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    // Mandar al taller: un problema reportado, un servicio o una alerta (fuga)
    public Map<String, Object> mandarTaller(Long id, Map<String, Object> d) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        Long idPend = largo(d == null ? null : d.get("idPendiente"));
        String quien = nombreDe(usuarioActual());
        if (idPend != null) {
            int n = jdbc.update("update vehiculo_pendientes set estado = 'EN_TALLER', fecha_actualizacion = ?, atendio = ? where id_pendiente = ? and id_vehiculo = ? and estado = 'ABIERTO'",
                    ahora(), quien, idPend, id);
            if (n == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "Ese pendiente ya se atendió");
        } else {
            String titulo = Optional.ofNullable(corto(txt(d == null ? null : d.get("titulo")), 200)).orElse("Servicio");
            jdbc.update("insert into vehiculo_pendientes (id_vehiculo, tipo, titulo, estado, km, fecha_creacion, fecha_actualizacion, atendio) values (?,?,?,?,?,?,?,?)",
                    id, "SERVICIO", titulo, "EN_TALLER", entero(v.get("km_actual")), ahora(), ahora(), quien);
            String clave = txt(d == null ? null : d.get("clave"));
            if (clave != null) quitarPospuesto(id, clave);
        }
        evento(id, "TALLER", "Se mandó al taller", quien);
        return Map.of("success", true);
    }

    // Ya quedó / No es nada. Si el taller arregló algo que el responsable reportaba "bien", su confianza baja sola.
    public Map<String, Object> cerrarPendiente(Long idPendiente, Map<String, Object> d) {
        soloAdmin();
        List<Map<String, Object>> l = jdbc.queryForList("select * from vehiculo_pendientes where id_pendiente = ?", idPendiente);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No existe");
        Map<String, Object> p = l.get(0);
        Long id = num(p.get("id_vehiculo"));
        String estado = "DESCARTADO".equals(txt(d == null ? null : d.get("estado"))) ? "DESCARTADO" : "RESUELTO";
        String trabajos = trabajos(d == null ? null : d.get("trabajos"));
        String quien = nombreDe(usuarioActual());
        jdbc.update("update vehiculo_pendientes set estado = ?, trabajos = ?, fecha_actualizacion = ?, atendio = ? where id_pendiente = ?", estado, trabajos, ahora(), quien, idPendiente);
        if ("RESUELTO".equals(estado)) {
            evento(id, "TALLER", "Quedó: " + p.get("titulo") + (trabajos != null ? " (" + trabajos + ")" : ""), quien);
            mantDesdeTrabajos(id, trabajos, entero(vehiculo(id).get("km_actual")), String.valueOf(p.get("titulo")), quien);
            if (trabajos != null && (trabajos.contains("Servicio") || trabajos.contains("Aceite"))) {
                jdbc.update("update vehiculos set servicio_km = km_actual, servicio_fecha = ? where id_vehiculo = ?", java.sql.Date.valueOf(LocalDate.now(MX)), id);
            }
            if (trabajos != null && !String.valueOf(p.get("tipo")).startsWith("PROBLEMA")) revisarContradiccion(id, trabajos, fechaHora(p.get("fecha_creacion")));
        } else evento(id, "TALLER", "Descartado: " + p.get("titulo"), quien);
        return Map.of("success", true);
    }

    private void revisarContradiccion(Long id, String trabajos, LocalDateTime desde) {
        List<Map<String, Object>> l = jdbc.queryForList("select id_revision, datos from vehiculo_revisiones where id_vehiculo = ? and fecha <= ? order by fecha desc limit 4",
                id, Timestamp.valueOf(desde == null ? LocalDateTime.now(MX) : desde));
        if (l.size() < 2) return;
        boolean todoBienFrenos = true, todoBienLlantas = true;
        for (Map<String, Object> x : l) {
            Map<?, ?> dat = leer(x.get("datos"));
            Map<?, ?> niv = dat.get("niveles") instanceof Map<?, ?> m ? m : Map.of();
            Map<?, ?> ll = dat.get("llantas") instanceof Map<?, ?> m2 ? m2 : Map.of();
            Integer fr = entero(niv.get("frenos"));
            if (fr == null || fr < 70) todoBienFrenos = false;
            if (ll.values().stream().anyMatch(s -> !"ok".equals(String.valueOf(s)))) todoBienLlantas = false;
        }
        boolean contradice = (trabajos.contains("Frenos") && todoBienFrenos) || (trabajos.contains("Llantas") && todoBienLlantas);
        if (contradice) {
            jdbc.update("update vehiculo_revisiones set contradicha = true where id_revision = ?", num(l.get(0).get("id_revision")));
            evento(id, "CONFIANZA", "El taller encontró algo que los Pit Stop reportaban bien", "DOZZER");
        }
    }

    public Map<String, Object> posponer(Long id, Map<String, Object> d) {
        soloAdmin();
        vehiculo(id);
        String clave = txt(d == null ? null : d.get("clave"));
        if (clave == null || !Set.of("poliza", "verificacion", "tenencia", "servicio", "fuga", "reporte", "doc").contains(clave)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Aviso no válido");
        int diasN = Math.max(1, Math.min(60, Optional.ofNullable(entero(d.get("dias"))).orElse(7)));
        jdbc.update("delete from vehiculo_pospuestos where id_vehiculo = ? and clave = ?", id, clave);
        jdbc.update("insert into vehiculo_pospuestos (id_vehiculo, clave, hasta) values (?,?,?)", id, clave, java.sql.Date.valueOf(LocalDate.now(MX).plusDays(diasN)));
        return Map.of("success", true);
    }

    private void quitarPospuesto(Long id, String clave) {
        jdbc.update("delete from vehiculo_pospuestos where id_vehiculo = ? and clave = ?", id, clave);
    }

    public Map<String, Object> calificarRevision(Long idRevision, String calificacion) {
        soloAdmin();
        if (!Set.of("OK", "FALSA", "BIEN").contains(calificacion)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Calificación no válida");
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo from vehiculo_revisiones where id_revision = ?", idRevision);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No existe");
        // BIEN: +5 de reconocimiento. FALSA: un reporte falso cuesta más que cualquier problema reportado.
        jdbc.update("update vehiculo_revisiones set puntos = case " +
                        "when ? = 'FALSA' then -30 " +
                        "when ? = 'BIEN' then (case when calificacion = 'FALSA' then 15 when calificacion = 'BIEN' then puntos else puntos + 5 end) " +
                        "else (case when calificacion = 'FALSA' then 10 when calificacion = 'BIEN' then puntos - 5 else puntos end) end, " +
                        "calificacion = ? where id_revision = ?", calificacion, calificacion, calificacion, idRevision);
        if ("FALSA".equals(calificacion)) evento(num(l.get(0).get("id_vehiculo")), "CONFIANZA", "Un Pit Stop se marcó como falso", nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    public Map<String, Object> recordar(Long id) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        Long per = num(v.get("id_persona_responsable"));
        Set<Long> ids = per == null ? Set.of() : new HashSet<>(jdbc.queryForList("select id_usuario from usuarios where id_persona = ? and activo", Long.class, per));
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "El responsable todavía no tiene acceso a DOZZER");
        push.enviarDespues(ids, "🏁 Tu Pit Stop semanal", "Tu " + Objects.toString(v.get("modelo"), "vehículo") + " " + v.get("placas") + " espera su revisión. Son 30 segundos.", "/?ir=pitstop", "pitstop-" + id);
        quitarPospuesto(id, "reporte");
        jdbc.update("insert into vehiculo_pospuestos (id_vehiculo, clave, hasta) values (?,?,?) on conflict do nothing", id, "reporte", java.sql.Date.valueOf(LocalDate.now(MX).plusDays(3)));
        return Map.of("success", true, "avisados", ids.size());
    }

    // Acceso del responsable: crea su cuenta (o le da una contraseña nueva) y prepara el mensaje para WhatsApp
    public Map<String, Object> darAcceso(Long id, Map<String, Object> d) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        Long per = num(v.get("id_persona_responsable"));
        if (per == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Primero elige al responsable del vehículo");
        Persona p = personaRepository.findById(per).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "La persona no existe"));
        String temporal = temporal();
        Optional<Usuario> existente = usuarioRepository.findAll().stream().filter(u -> u.getPersona() != null && per.equals(u.getPersona().getIdPersona())).findFirst();
        Usuario u;
        if (existente.isPresent()) {
            u = existente.get();
            if (u.getRoles().stream().anyMatch(r -> "ADMIN".equalsIgnoreCase(r.getNombre()))) throw new ResponseStatusException(HttpStatus.CONFLICT, "Es administrador: que use su contraseña");
            u.setActivo(true);
        } else {
            String correo = Optional.ofNullable(txt(d == null ? null : d.get("correo"))).orElse(p.getCorreo());
            if (correo == null || !correo.contains("@")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Escribe el correo del responsable");
            correo = correo.trim().toLowerCase();
            if (usuarioRepository.findByCorreoIgnoreCase(correo).isPresent()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Ese correo ya lo usa otra cuenta");
            u = new Usuario();
            u.setCorreo(correo);
            u.setPersona(p);
            u.setActivo(true);
            if (u.getFechaCreacion() == null) u.setFechaCreacion(LocalDateTime.now(MX));
            Rol empleado = rolRepository.findByNombre("EMPLEADO").orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "No existe el rol EMPLEADO"));
            u.setRoles(new HashSet<>(Set.of(empleado)));
            if (p.getSede() != null) u.getSedes().add(p.getSede());
        }
        u.setPassword(passwordEncoder.encode(temporal));
        u.setDebeCambiarPassword(true);
        usuarioRepository.save(u);
        evento(id, "ACCESO", "Se dio acceso a DOZZER a " + p.getNombreCompleto(), nombreDe(usuarioActual()));
        String mensaje = "Hola " + primerNombre(p.getNombreCompleto()) + ", ya tienes acceso a DOZZER para el control de tu vehículo " + v.get("placas") + ".\n\n"
                + "Entra a https://dozzer.pages.dev\nCorreo: " + u.getCorreo() + "\nContraseña temporal: " + temporal + "\n\n"
                + "Al entrar te pedirá una contraseña nueva. Cada lunes haz tu Pit Stop: son 30 segundos.";
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("correo", u.getCorreo());
        r.put("password", temporal);
        r.put("mensaje", mensaje);
        return r;
    }

    // Administradores de flota (solo el administrador general los elige)
    @Transactional(readOnly = true)
    public List<Map<String, Object>> administradoresFlota() {
        if (!esAdminGeneral()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Solo el administrador");
        return jdbc.queryForList("select u.id_usuario, u.correo, p.nombre_completo nombre, " +
                "exists(select 1 from usuario_roles ur join roles r on r.id = ur.id_rol where ur.id_usuario = u.id_usuario and r.nombre = 'FLOTA') flota, " +
                "exists(select 1 from usuario_roles ur join roles r on r.id = ur.id_rol where ur.id_usuario = u.id_usuario and r.nombre = 'ADMIN') admin " +
                "from usuarios u left join cat_personas p on p.id_persona = u.id_persona where u.activo order by coalesce(p.nombre_completo, u.correo)");
    }

    public Map<String, Object> cambiarAdministradorFlota(Long idUsuario, boolean activo) {
        if (!esAdminGeneral()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Solo el administrador");
        Long rol = jdbc.queryForObject("select id from roles where nombre = 'FLOTA'", Long.class);
        jdbc.update("delete from usuario_roles where id_usuario = ? and id_rol = ?", idUsuario, rol);
        if (activo) jdbc.update("insert into usuario_roles (id_usuario, id_rol) values (?, ?)", idUsuario, rol);
        return Map.of("success", true);
    }

    // ===================== Pit Stop del responsable =====================

    // El vehículo se puede revisar si es suyo o si escaneó el QR que trae pegado (cambio de unidad)
    private Map<String, Object> vehiculoParaRevisar(Long id, String qr) {
        Map<String, Object> v = vehiculo(id);
        Usuario u = usuarioActual();
        boolean suyo = Objects.equals(num(v.get("id_persona_responsable")), idPersona(u));
        boolean porQr = qr != null && qr.trim().equalsIgnoreCase(String.valueOf(v.get("codigo_qr")));
        if (!suyo && !porQr && !esAdminFlota()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Escanea el QR del vehículo que traes");
        return v;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> porQr(String codigo) {
        String c = codigo == null ? "" : codigo.trim().toUpperCase();
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo, marca, modelo, placas, color, id_persona_responsable, responsable_nombre, numero_economico, etiqueta_fecha from vehiculos where activo and upper(codigo_qr) = ?", c);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ese QR no es de ningún vehículo de DOZZER");
        Map<String, Object> m = new LinkedHashMap<>(l.get(0));
        Long yo = idPersona(usuarioActual());
        m.put("etiquetada", m.remove("etiqueta_fecha") != null);
        m.put("admin", esAdminFlota());
        m.put("es_mio", Objects.equals(num(m.get("id_persona_responsable")), yo));
        m.put("qr", c);
        m.put("tengo_persona", yo != null);
        Map<String, Object> activa = asignacionActiva(num(m.get("id_vehiculo")));
        m.put("asignacion", activa);
        m.put("es_titular", yo != null && activa != null && yo.equals(num(activa.get("id_persona_anterior"))));
        m.put("solicitado", yo != null && nz(jdbc.queryForObject("select count(*) from vehiculo_asignaciones where id_vehiculo = ? and id_persona = ? and estado = 'SOLICITADA'",
                Integer.class, num(m.get("id_vehiculo")), yo)) > 0);
        return m;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pitstop(Long id, String qr) {
        Map<String, Object> v = vehiculoParaRevisar(id, qr);
        LocalDate hoy = LocalDate.now(MX);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id_vehiculo", id);
        r.put("marca", v.get("marca")); r.put("modelo", v.get("modelo")); r.put("placas", v.get("placas")); r.put("color", v.get("color"));
        Integer km = entero(v.get("km_actual"));
        r.put("km_anterior", km);
        r.put("km_semana", kmPorSemana(id));
        r.put("km_fecha", v.get("km_fecha"));
        Map<String, Object> srv = servicio(v, hoy);
        r.put("servicio_restan_km", srv.get("restan_km"));
        r.put("servicio_cada_km", Optional.ofNullable(entero(v.get("servicio_cada_km"))).orElse(10000));
        Integer hecha = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_vehiculo = ? and semana = ?", Integer.class, id, semana(LocalDateTime.now(MX)));
        r.put("ya_esta_semana", hecha != null && hecha > 0);
        // Preguntas que cambian cada semana según lo que toca revisar
        List<Map<String, Object>> preguntas = new ArrayList<>();
        Integer skm = entero(v.get("servicio_km"));
        int cada = Optional.ofNullable(entero(v.get("servicio_cada_km"))).orElse(10000);
        if (km != null && skm != null && km - skm >= cada * 0.75) {
            preguntas.add(Map.of("campo", "aceite", "texto", "Llevas " + fmt(km - skm) + " km sin cambio de aceite. Revisa bien este nivel."));
        }
        List<Map<String, Object>> ult = jdbc.queryForList("select datos from vehiculo_revisiones where id_vehiculo = ? order by fecha desc limit 1", id);
        if (!ult.isEmpty()) {
            Map<?, ?> dat = leer(ult.get(0).get("datos"));
            if (dat.get("llantas") instanceof Map<?, ?> ll) for (Map.Entry<?, ?> e : ll.entrySet()) {
                if (!"ok".equals(String.valueOf(e.getValue()))) preguntas.add(Map.of("campo", "llanta_" + e.getKey(), "texto", "La semana pasada reportaste esta llanta. ¿Ya se arregló?"));
            }
            if (dat.get("niveles") instanceof Map<?, ?> nv) for (Map.Entry<?, ?> e : nv.entrySet()) {
                Integer val = entero(e.getValue());
                if (val != null && val < 40 && !"aceite".equals(String.valueOf(e.getKey()))) preguntas.add(Map.of("campo", String.valueOf(e.getKey()), "texto", "La semana pasada estaba bajo. ¿Ya se rellenó?"));
            }
            if (dat.get("fuga") instanceof Map<?, ?> fg && Boolean.TRUE.equals(fg.get("hay")) && !"transparente".equals(String.valueOf(fg.get("color"))))
                preguntas.add(Map.of("campo", "fuga", "texto", "La semana pasada viste una mancha debajo. Fíjate si sigue goteando."));
            if (dat.get("testigos") instanceof List<?> tl && !tl.isEmpty())
                preguntas.add(Map.of("campo", "testigo", "texto", "La semana pasada había " + (tl.size() == 1 ? "un testigo encendido" : tl.size() + " testigos encendidos") + ". ¿Siguen prendidos?"));
        }
        r.put("preguntas", preguntas);
        r.put("hoy", hoy.toString());
        return r;
    }

    public Map<String, Object> registrarRevision(Long id, String qr, Integer km, Integer segundos, String datosJson, byte[] foto, String tipoFoto) {
        return registrarRevision(id, qr, km, segundos, datosJson, foto, tipoFoto, null, null);
    }

    public Map<String, Object> registrarRevision(Long id, String qr, Integer km, Integer segundos, String datosJson, byte[] foto, String tipoFoto,
                                                 byte[] fotoLimpieza, String tipoFotoLimpieza) {
        Map<String, Object> v = vehiculoParaRevisar(id, qr);
        Usuario u = usuarioActual();
        LocalDateTime ahora = LocalDateTime.now(MX);
        if (km == null || km < 0 || km > 3_000_000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Escribe el kilometraje del tablero");
        Integer anterior = entero(v.get("km_actual"));
        if (anterior != null && km < anterior) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El kilometraje no puede ser menor que el último reportado (" + fmt(anterior) + " km)");
        Map<String, Object> datos = new LinkedHashMap<>();
        leer(datosJson).forEach((k, x) -> datos.put(String.valueOf(k), x));
        if (datos.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Faltan los datos del Pit Stop");

        // ---- Qué está mal (el sistema lo convierte en pendientes) ----
        List<String[]> problemas = new ArrayList<>();   // {titulo, gravedad}
        Map<String, String> nombresLlanta = Map.of("di", "delantera izquierda", "dd", "delantera derecha", "ti", "trasera izquierda", "td", "trasera derecha");
        if (datos.get("llantas") instanceof Map<?, ?> ll) for (Map.Entry<?, ?> e : ll.entrySet()) {
            String est = String.valueOf(e.getValue()), n = nombresLlanta.getOrDefault(String.valueOf(e.getKey()), String.valueOf(e.getKey()));
            if ("baja".equals(est)) problemas.add(new String[]{"Llanta " + n + " baja", "leve"});
            else if ("mal".equals(est)) problemas.add(new String[]{"Llanta " + n + " en mal estado", "grave"});
        }
        Map<String, String> nombresLuz = Map.of("fi", "faro izquierdo", "fd", "faro derecho", "ti", "calavera izquierda", "td", "calavera derecha");
        if (datos.get("luces") instanceof Map<?, ?> lu) for (Map.Entry<?, ?> e : lu.entrySet()) {
            if ("falla".equals(String.valueOf(e.getValue()))) problemas.add(new String[]{"Falla en " + nombresLuz.getOrDefault(String.valueOf(e.getKey()), "una luz"), "leve"});
        }
        // Niveles: 100 lleno (MAX), 70 bien, 30 en el mínimo, 10 debajo del mínimo; null = el vehículo no lo tiene
        Map<String, String> nombresNivel = Map.of("aceite", "Aceite de motor", "anticongelante", "Anticongelante", "frenos", "Líquido de frenos",
                "direccion", "Líquido de dirección", "limpia", "Limpiaparabrisas");
        Set<String> nivelesCriticos = Set.of("aceite", "frenos", "anticongelante");
        if (datos.get("niveles") instanceof Map<?, ?> nv) for (Map.Entry<?, ?> e : nv.entrySet()) {
            Integer val = entero(e.getValue());
            String k = String.valueOf(e.getKey());
            if (val == null || val >= 35) continue;
            if (val < 20) problemas.add(new String[]{nombresNivel.getOrDefault(k, k) + " debajo del mínimo", nivelesCriticos.contains(k) ? "grave" : "leve"});
            else problemas.add(new String[]{nombresNivel.getOrDefault(k, k) + " en el mínimo", "leve"});
        }
        // Cómo se ve el líquido (no solo cuánto hay)
        Map<String, String[]> aspectos = Map.of(
                "aceite:oscuro", new String[]{"Aceite de motor muy oscuro (toca cambio)", "leve"},
                "aceite:lechoso", new String[]{"Aceite lechoso o espumoso (posible junta de cabeza)", "grave"},
                "anticongelante:sucio", new String[]{"Anticongelante sucio u oxidado", "leve"},
                "anticongelante:aceitoso", new String[]{"Anticongelante con aceite (posible junta de cabeza)", "grave"},
                "frenos:oscuro", new String[]{"Líquido de frenos oscuro (toca cambio)", "leve"});
        if (datos.get("aspecto") instanceof Map<?, ?> as) for (Map.Entry<?, ?> e : as.entrySet()) {
            String[] p = aspectos.get(e.getKey() + ":" + e.getValue());
            if (p != null) problemas.add(p);
        }
        // Manchas debajo del vehículo: el color dice qué está tirando (transparente es agua del aire acondicionado)
        Map<String, String[]> fugas = Map.of(
                "negro", new String[]{"Fuga de aceite de motor (mancha negra o café)", "grave"},
                "verde", new String[]{"Fuga de anticongelante (mancha verde o rosa)", "grave"},
                "rojo", new String[]{"Fuga de transmisión o dirección (mancha roja)", "grave"},
                "amarillo", new String[]{"Posible fuga de líquido de frenos (mancha amarilla aceitosa)", "grave"},
                "azul", new String[]{"Fuga de limpiaparabrisas (mancha azul)", "leve"});
        if (datos.get("fuga") instanceof Map<?, ?> fg && Boolean.TRUE.equals(fg.get("hay"))) {
            String[] p = fugas.get(String.valueOf(fg.get("color")));
            if (p != null) problemas.add(p);
        }
        Map<String, String> nombresTestigo = Map.ofEntries(Map.entry("motor", "Check engine"), Map.entry("aceite", "Presión de aceite"), Map.entry("bateria", "Batería / carga"),
                Map.entry("temperatura", "Temperatura del motor"), Map.entry("frenos", "Sistema de frenos"), Map.entry("direccion", "Dirección asistida"),
                Map.entry("bolsa", "Bolsa de aire"), Map.entry("abs", "ABS"), Map.entry("llantas", "Presión de llantas"), Map.entry("estabilidad", "Control de estabilidad"),
                Map.entry("balatas", "Desgaste de balatas"), Map.entry("servicio", "Servicio requerido"), Map.entry("diesel", "Precalentamiento / filtro diésel"),
                Map.entry("transmision", "Transmisión"));
        // Rojos: detenerse. Ámbar: revisar pronto. El check engine parpadeando también es grave (daña el catalizador).
        Set<String> testigosGraves = Set.of("aceite", "temperatura", "frenos", "bateria", "direccion", "bolsa", "transmision");
        boolean parpadea = Boolean.TRUE.equals(datos.get("motor_parpadea"));
        if (datos.get("testigos") instanceof List<?> ts) for (Object t : ts) {
            String k = String.valueOf(t);
            boolean grave = testigosGraves.contains(k) || ("motor".equals(k) && parpadea);
            problemas.add(new String[]{"Testigo encendido: " + nombresTestigo.getOrDefault(k, k) + ("motor".equals(k) && parpadea ? " (parpadeando)" : ""), grave ? "grave" : "leve"});
        }
        boolean golpe = datos.get("golpe") instanceof Map<?, ?> g && Boolean.TRUE.equals(g.get("hay"));
        if (golpe) {
            if (foto == null || foto.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Toma una foto del golpe");
            String nota = datos.get("golpe") instanceof Map<?, ?> g2 && g2.get("nota") != null ? corto(String.valueOf(g2.get("nota")).trim(), 120) : null;
            problemas.add(new String[]{"Golpe o daño en la carrocería" + (nota != null && !nota.isBlank() ? ": " + nota : ""), "leve"});
        }

        // Limpieza del interior (los celulares con la versión anterior no la mandan: se acepta sin ella)
        String limpieza = datos.get("limpieza") == null || String.valueOf(datos.get("limpieza")).isBlank() ? null : limpiezaValida(String.valueOf(datos.get("limpieza")));
        if (limpieza != null && sucio(limpieza) && (fotoLimpieza == null || fotoLimpieza.length == 0))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Toma una foto del interior como evidencia");
        if ("MUY_SUCIO".equals(limpieza)) problemas.add(new String[]{"Interior muy sucio: mandar a limpieza", "leve"});

        // ---- ¿Se ve raro? (no se rechaza: se le avisa al administrador) ----
        List<String> sospechas = new ArrayList<>();
        Integer porSemana = kmPorSemana(id);
        int recorridos = anterior == null ? 0 : km - anterior;
        if (segundos != null && segundos < 10) sospechas.add("llenado en " + segundos + " segundos");
        if (anterior != null && porSemana != null && porSemana > 0 && recorridos > Math.max(porSemana * 4, 2500)) sospechas.add("salto de " + fmt(recorridos) + " km (normal: ~" + fmt(porSemana) + ")");
        if (anterior != null && recorridos == 0) {
            List<Integer> prev = jdbc.queryForList("select km_recorridos from vehiculo_revisiones where id_vehiculo = ? order by fecha desc limit 2", Integer.class, id);
            if (prev.size() == 2 && prev.stream().allMatch(x -> x != null && x == 0)) sospechas.add("el kilometraje no cambia en 3 semanas");
        }
        String sospecha = sospechas.isEmpty() ? null : corto(String.join(", ", sospechas), 300);

        // ---- Puntos: se ganan por reportar a tiempo; reportar problemas nunca quita ----
        Long per = idPersona(u);
        String sem = semana(ahora);
        Integer yaSemana = per == null ? 1 : jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_persona = ? and semana = ?", Integer.class, per, sem);
        int racha = per == null ? 0 : racha(per, sem, true);
        int puntos = (yaSemana != null && yaSemana == 0) ? 10 + (racha >= 4 ? 5 : 0) : 0;

        String fotoKey = null;
        if (foto != null && foto.length > 0) {
            if (foto.length > 8 * 1024 * 1024) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La foto es demasiado grande");
            fotoKey = fotoStorage.guardar("vehiculos/" + id + "-" + UUID.randomUUID().toString().substring(0, 8), foto,
                    tipoFoto != null && tipoFoto.startsWith("image/") ? tipoFoto : "image/jpeg");
        }
        String datosTxt;
        try { datosTxt = JSON.writeValueAsString(datos); } catch (Exception e) { datosTxt = "{}"; }
        final String fk = fotoKey, dt = datosTxt;
        final int pts = puntos;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("insert into vehiculo_revisiones (id_vehiculo, id_usuario, id_persona, quien, fecha, semana, km, km_recorridos, datos, problemas, segundos, puntos, sospecha, calificacion, foto_key) " +
                    "values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", new String[]{"id_revision"});
            ps.setLong(1, id); ps.setLong(2, u.getIdUsuario()); ps.setObject(3, per); ps.setString(4, corto(nombreDe(u), 180));
            ps.setTimestamp(5, Timestamp.valueOf(ahora)); ps.setString(6, sem); ps.setInt(7, km); ps.setObject(8, anterior == null ? null : recorridos);
            ps.setString(9, dt); ps.setInt(10, problemas.size()); ps.setObject(11, segundos); ps.setInt(12, pts); ps.setString(13, sospecha);
            ps.setString(14, sospecha == null ? "OK" : "REVISAR"); ps.setString(15, fk);
            return ps;
        }, kh);
        Long idRev = kh.getKey().longValue();
        jdbc.update("update vehiculos set km_actual = ?, km_fecha = ? where id_vehiculo = ?", km, Timestamp.valueOf(ahora), id);
        if (limpieza != null) guardarLimpieza(id, "PITSTOP", limpieza, idRev, per, nombreDe(u), per, nombreDe(u), fotoLimpieza, tipoFotoLimpieza);

        // Pendientes nuevos (sin repetir los que ya están abiertos)
        int nuevos = 0;
        for (String[] p : problemas) {
            Integer ya = jdbc.queryForObject("select count(*) from vehiculo_pendientes where id_vehiculo = ? and titulo = ? and estado in ('ABIERTO','EN_TALLER')", Integer.class, id, corto(p[0], 200));
            if (ya != null && ya > 0) continue;
            jdbc.update("insert into vehiculo_pendientes (id_vehiculo, tipo, titulo, estado, id_revision, km, fecha_creacion) values (?,?,?,?,?,?,?)",
                    id, "grave".equals(p[1]) ? "PROBLEMA_GRAVE" : "PROBLEMA", corto(p[0], 200), "ABIERTO", idRev, km, Timestamp.valueOf(ahora));
            nuevos++;
        }
        if (nuevos > 0) avisarAdmins("🔧 " + Objects.toString(v.get("placas"), "") + ": " + problemas.get(0)[0] + (problemas.size() > 1 ? " y " + (problemas.size() - 1) + " más" : ""),
                "Reportó " + nombreDe(u) + ". Toca para decidir.", "pendiente-" + id);

        LocalDate hoy = ahora.toLocalDate();
        Map<String, Object> estado = resumen(vehiculo(id), hoy, false);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("salud", estado.get("salud"));
        r.put("semaforo", estado.get("semaforo"));
        r.put("desglose", estado.get("desglose"));
        r.put("graves", problemas.stream().filter(p -> "grave".equals(p[1])).count());
        r.put("puntos", pts);
        r.put("problemas", problemas.size());
        r.put("km_recorridos", anterior == null ? null : recorridos);
        if (per != null) r.put("yo", marcador(per, hoy));
        return r;
    }

    // ===================== Racha, confianza, nivel y podio =====================

    private int racha(Long idPersona, String semanaActual, boolean incluirActual) {
        Set<String> semanas = new HashSet<>(jdbc.queryForList("select distinct semana from vehiculo_revisiones where id_persona = ? and coalesce(calificacion,'OK') <> 'FALSA'", String.class, idPersona));
        if (incluirActual) semanas.add(semanaActual);
        LocalDate d = LocalDate.now(MX);
        // Si esta semana aún no reporta, la racha se cuenta desde la semana pasada (todavía tiene tiempo)
        if (!semanas.contains(semana(d.atStartOfDay()))) d = d.minusWeeks(1);
        int n = 0;
        while (semanas.contains(semana(d.atStartOfDay())) && n < 520) { n++; d = d.minusWeeks(1); }
        return n;
    }

    private Map<String, Object> marcador(Long idPersona, LocalDate hoy) {
        Map<String, Object> m = new LinkedHashMap<>();
        int racha = racha(idPersona, semana(hoy.atStartOfDay()), false);
        Integer total = jdbc.queryForObject("select coalesce(sum(puntos),0) from vehiculo_revisiones where id_persona = ?", Integer.class, idPersona);
        Integer mes = jdbc.queryForObject("select coalesce(sum(puntos),0) from vehiculo_revisiones where id_persona = ? and fecha >= ?", Integer.class, idPersona,
                Timestamp.valueOf(hoy.withDayOfMonth(1).atStartOfDay()));
        Integer hecha = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_persona = ? and semana = ?", Integer.class, idPersona, semana(LocalDateTime.now(MX)));
        m.put("racha", racha);
        m.put("puntos_total", total);
        m.put("puntos_mes", mes);
        m.put("nivel", nivel(total == null ? 0 : total));
        m.put("confianza", confianza(idPersona));
        m.put("hecho_esta_semana", hecha != null && hecha > 0);
        List<Map<String, Object>> podio = podioLista(hoy);
        for (int i = 0; i < podio.size(); i++) if (Objects.equals(num(podio.get(i).get("id_persona")), idPersona)) { m.put("lugar", i + 1); break; }
        m.put("participantes", podio.size());
        return m;
    }

    private int confianza(Long idPersona) {
        LocalDateTime desde = LocalDateTime.now(MX).minusMonths(6);
        Integer falsas = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_persona = ? and calificacion = 'FALSA' and fecha >= ?", Integer.class, idPersona, Timestamp.valueOf(desde));
        Integer contra = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_persona = ? and contradicha and fecha >= ?", Integer.class, idPersona, Timestamp.valueOf(desde));
        Integer revisar = jdbc.queryForObject("select count(*) from vehiculo_revisiones where id_persona = ? and calificacion = 'REVISAR'", Integer.class, idPersona);
        return Math.max(0, 100 - 25 * nz(falsas) - 15 * nz(contra) - 5 * nz(revisar));
    }

    private static String nivel(int total) {
        return total >= 400 ? "Oro" : total >= 150 ? "Plata" : "Bronce";
    }

    private List<Map<String, Object>> podioLista(LocalDate hoy) {
        return jdbc.queryForList("select v.id_persona_responsable id_persona, max(v.responsable_nombre) nombre, " +
                "coalesce((select sum(r.puntos) from vehiculo_revisiones r where r.id_persona = v.id_persona_responsable and r.fecha >= ?), 0) puntos " +
                "from vehiculos v where v.activo and v.id_persona_responsable is not null group by v.id_persona_responsable order by puntos desc, nombre",
                Timestamp.valueOf(hoy.withDayOfMonth(1).atStartOfDay()));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> podio() {
        usuarioActual();
        LocalDate hoy = LocalDate.now(MX);
        Long yo = idPersona(usuarioActual());
        List<Map<String, Object>> lista = new ArrayList<>();
        for (Map<String, Object> x : podioLista(hoy)) {
            Long p = num(x.get("id_persona"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("nombre", x.get("nombre"));
            m.put("puntos", x.get("puntos"));
            m.put("racha", racha(p, semana(hoy.atStartOfDay()), false));
            Integer total = jdbc.queryForObject("select coalesce(sum(puntos),0) from vehiculo_revisiones where id_persona = ?", Integer.class, p);
            m.put("nivel", nivel(nz(total)));
            m.put("confianza", confianza(p));
            m.put("yo", Objects.equals(p, yo));
            lista.add(m);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("mes", hoy.getMonthValue());
        r.put("anio", hoy.getYear());
        r.put("lista", lista);
        return r;
    }

    // ===================== Avisos automáticos =====================

    // Cada mañana: vencimientos a 30, 7, 1 y 0 días (los vencidos se recuerdan los lunes)
    @Scheduled(cron = "0 5 8 * * *", zone = "America/Mexico_City")
    public void avisarVencimientos() {
        try {
            LocalDate hoy = LocalDate.now(MX);
            boolean lunes = hoy.getDayOfWeek() == DayOfWeek.MONDAY;
            List<String> lineas = new ArrayList<>();
            for (Map<String, Object> v : jdbc.queryForList("select placas, modelo, poliza_vigencia, proxima_verificacion from vehiculos where activo")) {
                for (String[] k : new String[][]{{"poliza_vigencia", "seguro"}, {"proxima_verificacion", "verificación"}}) {
                    LocalDate f = fecha(v.get(k[0]));
                    if (f == null) continue;
                    long d = ChronoUnit.DAYS.between(hoy, f);
                    if (HITOS.contains(d) || (d < 0 && lunes)) lineas.add(v.get("placas") + " " + k[1] + " (" + (d < 0 ? "venció hace " + dias(-d) : d == 0 ? "hoy" : "en " + dias(d)) + ")");
                }
            }
            if (!lineas.isEmpty()) avisarAdmins("🚗 " + lineas.size() + (lineas.size() == 1 ? " vencimiento en la flota" : " vencimientos en la flota"),
                    String.join(" · ", lineas.subList(0, Math.min(3, lineas.size()))) + (lineas.size() > 3 ? " y " + (lineas.size() - 3) + " más" : ""), "flota-" + hoy);
        } catch (Exception e) { log.warn("No se pudieron preparar los avisos de la flota: {}", e.getMessage()); }
    }

    // Lunes: recordatorio del Pit Stop. Jueves: solo a quien no lo ha hecho.
    @Scheduled(cron = "0 0 9 * * MON,THU", zone = "America/Mexico_City")
    public void recordarPitStop() {
        try {
            String sem = semana(LocalDateTime.now(MX));
            Set<Long> ids = new HashSet<>(jdbc.queryForList("select distinct u.id_usuario from vehiculos v join usuarios u on u.id_persona = v.id_persona_responsable and u.activo " +
                    "where v.activo and not exists (select 1 from vehiculo_revisiones r where r.id_persona = v.id_persona_responsable and r.semana = ?)", Long.class, sem));
            if (!ids.isEmpty()) push.enviarDespues(ids, "🏁 Pit Stop semanal", "Revisa tu vehículo: 30 segundos y sumas puntos para el podio.", "/?ir=pitstop", "pitstop-" + sem);
        } catch (Exception e) { log.warn("No se pudo recordar el Pit Stop: {}", e.getMessage()); }
    }

    private void avisarAdmins(String titulo, String cuerpo, String etiqueta) {
        Set<Long> flota = new HashSet<>(jdbc.queryForList("select distinct ur.id_usuario from usuario_roles ur join roles r on r.id = ur.id_rol join usuarios u on u.id_usuario = ur.id_usuario where r.nombre = 'FLOTA' and u.activo", Long.class));
        // Si nadie administra la flota, avisa a los administradores generales
        if (flota.isEmpty()) flota = new HashSet<>(jdbc.queryForList("select distinct ur.id_usuario from usuario_roles ur join roles r on r.id = ur.id_rol join usuarios u on u.id_usuario = ur.id_usuario where r.nombre = 'ADMIN' and u.activo", Long.class));
        if (!flota.isEmpty()) push.enviarDespues(flota, titulo, cuerpo, "/?ir=flota", etiqueta);
    }

    // ===================== Limpieza del interior =====================
    // Se califica con caritas. La foto solo se pide cuando está sucio, se comprime en el celular
    // y por vehículo se guardan nada más las últimas FOTOS_LIMPIEZA (las anteriores se borran de la nube).

    static final List<String> LIMPIEZAS = List.of("IMPECABLE", "LIMPIO", "SUCIO", "MUY_SUCIO");
    static final Map<String, String> NOMBRES_LIMPIEZA = Map.of("IMPECABLE", "impecable", "LIMPIO", "limpio", "SUCIO", "sucio", "MUY_SUCIO", "muy sucio");
    private static final int FOTOS_LIMPIEZA = 3;
    private static final int MAX_FOTO_LIMPIEZA = 2 * 1024 * 1024;

    private static String limpiezaValida(String l) {
        String x = l == null ? "" : l.trim().toUpperCase(Locale.ROOT);
        if (!LIMPIEZAS.contains(x)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Califica cómo está el interior");
        return x;
    }

    private static boolean sucio(String l) { return "SUCIO".equals(l) || "MUY_SUCIO".equals(l); }

    private void guardarLimpieza(Long id, String momento, String calif, Long idRev, Long idPersona, String quien, Long idResp, String respNombre, byte[] foto, String tipo) {
        String fk = null;
        if (foto != null && foto.length > 0 && sucio(calif)) {
            if (foto.length > MAX_FOTO_LIMPIEZA) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La foto es demasiado grande");
            fk = fotoStorage.guardar("vehiculos/limpieza/" + id + "-" + UUID.randomUUID().toString().substring(0, 8), foto,
                    tipo != null && tipo.startsWith("image/") ? tipo : "image/jpeg");
        }
        jdbc.update("insert into vehiculo_limpiezas (id_vehiculo, fecha, momento, calificacion, id_persona, quien, id_persona_responsable, responsable_nombre, foto_key, id_revision) values (?,?,?,?,?,?,?,?,?,?)",
                id, ahora(), momento, calif, idPersona, corto(quien, 180), idResp, corto(respNombre, 180), fk, idRev);
        if (fk == null) return;
        // Solo las últimas fotos de limpieza de cada vehículo: las anteriores se borran para no llenar el espacio
        for (Map<String, Object> x : jdbc.queryForList("select id_limpieza, foto_key from vehiculo_limpiezas where id_vehiculo = ? and foto_key is not null " +
                "order by fecha desc, id_limpieza desc offset ?", id, FOTOS_LIMPIEZA)) {
            jdbc.update("update vehiculo_limpiezas set foto_key = null where id_limpieza = ?", num(x.get("id_limpieza")));
            try { fotoStorage.borrar(String.valueOf(x.get("foto_key"))); } catch (Exception e) { log.warn("No se pudo borrar una foto de limpieza: {}", e.getMessage()); }
        }
    }

    // Al entregar un préstamo (ENTREGA: cómo lo dejo) o al llevarse la unidad de otra persona (RECIBE: cómo me la dejaron)
    public Map<String, Object> registrarLimpieza(Long id, String momento, String calificacion, String qr, byte[] foto, String tipo) {
        Map<String, Object> v = vehiculoParaRevisar(id, qr);
        String m = momento == null ? "" : momento.trim().toUpperCase(Locale.ROOT);
        if (!m.equals("ENTREGA") && !m.equals("RECIBE")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Momento no válido");
        String calif = limpiezaValida(calificacion);
        if (sucio(calif) && (foto == null || foto.length == 0)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Toma una foto del interior como evidencia");
        Usuario u = usuarioActual();
        Long yo = idPersona(u);
        String nombre = nombreDe(u);
        // A quién se le atribuye: quien lo entrega, o quien lo traía antes de recibirlo
        Long resp = m.equals("ENTREGA") ? yo : num(v.get("id_persona_responsable"));
        String respNombre = m.equals("ENTREGA") ? nombre : (String) v.get("responsable_nombre");
        guardarLimpieza(id, m, calif, null, yo, nombre, resp, respNombre, foto, tipo);
        String placas = Objects.toString(v.get("placas"), "");
        String txt = NOMBRES_LIMPIEZA.get(calif);
        evento(id, "LIMPIEZA", m.equals("ENTREGA") ? nombre + " lo entregó " + txt
                : nombre + " lo recibió " + txt + (respNombre != null && !Objects.equals(resp, yo) ? " (lo traía " + respNombre + ")" : ""), nombre);
        if (sucio(calif)) {
            avisarAdmins("🧽 " + placas + ": " + (m.equals("ENTREGA") ? "lo entregaron " : "lo dejaron ") + txt,
                    m.equals("ENTREGA") ? "Lo entregó " + nombre + ". Hay foto de evidencia."
                            : nombre + " lo recibió así" + (respNombre != null ? " de " + respNombre : "") + ". Hay foto de evidencia.", "limp-" + id);
            if ("MUY_SUCIO".equals(calif)) {
                Integer ya = jdbc.queryForObject("select count(*) from vehiculo_pendientes where id_vehiculo = ? and titulo = ? and estado in ('ABIERTO','EN_TALLER')",
                        Integer.class, id, "Interior muy sucio: mandar a limpieza");
                if (ya == null || ya == 0) jdbc.update("insert into vehiculo_pendientes (id_vehiculo, tipo, titulo, detalle, estado, km, fecha_creacion) values (?,?,?,?,?,?,?)",
                        id, "PROBLEMA", "Interior muy sucio: mandar a limpieza", corto((m.equals("ENTREGA") ? "Lo entregó " : "Lo traía ") + Objects.toString(respNombre, "—"), 500),
                        "ABIERTO", entero(v.get("km_actual")), ahora());
            }
        }
        return Map.of("success", true);
    }

    private List<Map<String, Object>> limpiezas(Long id) {
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map<String, Object> x : jdbc.queryForList("select fecha, momento, calificacion, quien, responsable_nombre, foto_key from vehiculo_limpiezas " +
                "where id_vehiculo = ? order by fecha desc, id_limpieza desc limit 15", id)) {
            Map<String, Object> m = new LinkedHashMap<>(x);
            Object k = m.remove("foto_key");
            m.put("foto_url", k == null ? null : fotoStorage.urlGrande(String.valueOf(k)));
            m.put("foto_mini", k == null ? null : fotoStorage.urlMini(String.valueOf(k)));
            r.add(m);
        }
        return r;
    }

    // ===================== Etiquetado QR de las unidades =====================
    // El QR de cada vehículo ya existe (codigo_qr). Aquí solo se lleva el control: impresa → pegada (escaneada por el administrador).

    // Se imprimieron sus etiquetas: quedan "por pegar" hasta que se escaneen
    public Map<String, Object> marcarEtiquetasImpresas(List<Long> ids) {
        soloAdmin();
        if (ids == null || ids.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige qué vehículos imprimir");
        Timestamp t = ahora();
        jdbc.batchUpdate("update vehiculos set etiqueta_impresa = ? where id_vehiculo = ? and activo",
                ids.stream().filter(Objects::nonNull).distinct().limit(500).map(i -> new Object[]{t, i}).toList());
        return Map.of("success", true);
    }

    // El administrador escanea el QR ya pegado en la unidad: queda etiquetada
    public Map<String, Object> confirmarEtiqueta(String codigo) {
        soloAdmin();
        String c = codigo == null ? "" : codigo.trim().toUpperCase().replaceAll("[^A-Z0-9]", "");
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo, placas, marca, modelo, numero_economico, etiqueta_fecha from vehiculos where activo and upper(codigo_qr) = ?", c);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ese QR no es de ningún vehículo de DOZZER (o es una etiqueta anterior que ya se reemplazó)");
        Map<String, Object> v = l.get(0);
        Long id = num(v.get("id_vehiculo"));
        boolean ya = v.get("etiqueta_fecha") != null;
        if (!ya) {
            String quien = nombreDe(usuarioActual());
            jdbc.update("update vehiculos set etiqueta_fecha = ?, etiqueta_quien = ?, etiqueta_impresa = coalesce(etiqueta_impresa, ?) where id_vehiculo = ?",
                    ahora(), corto(quien, 180), ahora(), id);
            evento(id, "ETIQUETA", "Se pegó la etiqueta QR en la unidad", quien);
        }
        Map<String, Object> r = new LinkedHashMap<>(v);
        r.remove("etiqueta_fecha");
        r.put("ya", ya);
        Map<String, Object> c2 = jdbc.queryForMap("select count(*) total, count(etiqueta_fecha) etiquetados from vehiculos where activo");
        r.putAll(c2);
        return r;
    }

    // Etiqueta dañada o perdida: nuevo QR. El anterior deja de funcionar y hay que volver a pegarla.
    public Map<String, Object> nuevaEtiqueta(Long id) {
        soloAdmin();
        vehiculo(id);
        String nuevo = UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase();
        jdbc.update("update vehiculos set codigo_qr = ?, etiqueta_impresa = null, etiqueta_fecha = null, etiqueta_quien = null, fecha_actualizacion = ? where id_vehiculo = ?",
                nuevo, ahora(), id);
        evento(id, "ETIQUETA", "Se generó una etiqueta QR nueva; la anterior ya no funciona", nombreDe(usuarioActual()));
        return Map.of("success", true, "codigo_qr", nuevo);
    }

    // ===================== Expediente: mantenimiento, papeles, fotos y préstamos =====================

    static final List<String> TIPOS_MANT = List.of("AFINACION", "ELECTRICO", "FRENOS", "LLANTAS", "HOJALATERIA", "LIMPIEZA", "SINIESTRO", "OTRO");
    static final Map<String, String> NOMBRES_MANT = Map.of("AFINACION", "Afinación / servicio", "ELECTRICO", "Servicio eléctrico", "FRENOS", "Suspensión y frenos",
            "LLANTAS", "Llantas", "HOJALATERIA", "Hojalatería y pintura", "LIMPIEZA", "Limpieza", "SINIESTRO", "Siniestro", "OTRO", "Otro");
    static final List<String> TIPOS_DOC = List.of("TARJETA", "FACTURA", "LICENCIA", "POLIZA", "VERIFICACION", "TENENCIA", "OTRO");
    static final List<String> POSICIONES_FOTO = List.of("frente", "atras", "izquierda", "derecha");
    private static final int MAX_DOC = 3 * 1024 * 1024;

    // El responsable (o quien lo trae prestado) y el administrador de flota pueden ver el expediente
    private Map<String, Object> vehiculoVisible(Long id) {
        Map<String, Object> v = vehiculo(id);
        if (!esAdminFlota() && !Objects.equals(num(v.get("id_persona_responsable")), idPersona(usuarioActual())))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Este vehículo no está a tu cargo");
        return v;
    }

    // Lo que se agrega a la ficha y a "Mi vehículo"
    private void expediente(Map<String, Object> r, Long id, Map<String, Object> v, boolean admin) {
        LocalDate hoy = LocalDate.now(MX);
        List<Map<String, Object>> mant = jdbc.queryForList("select id_mantenimiento, tipo, fecha, km, km_proximo, fecha_proxima, costo, detalle, quien, fecha_registro " +
                "from vehiculo_mantenimientos where id_vehiculo = ? order by fecha desc nulls last, id_mantenimiento desc limit 80", id);
        r.put("mantenimientos", mant);
        // Resumen por tipo: lo último que se hizo de cada cosa
        List<Map<String, Object>> porTipo = new ArrayList<>();
        for (String t : TIPOS_MANT) {
            Map<String, Object> ult = mant.stream().filter(m -> t.equals(m.get("tipo"))).findFirst().orElse(null);
            if (ult == null && ("SINIESTRO".equals(t) || "OTRO".equals(t))) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tipo", t);
            m.put("nombre", NOMBRES_MANT.get(t));
            m.put("fecha", ult == null ? null : ult.get("fecha"));
            m.put("detalle", ult == null ? null : ult.get("detalle"));
            m.put("veces", mant.stream().filter(x -> t.equals(x.get("tipo"))).count());
            porTipo.add(m);
        }
        r.put("mant_resumen", porTipo);
        r.put("mant_proximo", proximoServicio(v, hoy));
        List<Map<String, Object>> docs = jdbc.queryForList("select id_documento, tipo, nombre, content_type, tamano, vigencia, quien, fecha from vehiculo_documentos " +
                "where id_vehiculo = ? order by tipo, fecha desc", id);
        for (Map<String, Object> d : docs) {
            LocalDate vig = fecha(d.get("vigencia"));
            d.put("estado", vig == null ? null : vig.isBefore(hoy) ? "rojo" : ChronoUnit.DAYS.between(hoy, vig) <= 30 ? "ambar" : "verde");
        }
        r.put("documentos", docs);
        List<Map<String, Object>> fotos = new ArrayList<>();
        for (Map<String, Object> f : jdbc.queryForList("select posicion, foto_key, fecha from vehiculo_fotos where id_vehiculo = ?", id)) {
            Map<String, Object> m = new LinkedHashMap<>();
            String k = String.valueOf(f.get("foto_key"));
            m.put("posicion", f.get("posicion"));
            m.put("mini", fotoStorage.urlMini(k));
            m.put("url", fotoStorage.urlGrande(k));
            m.put("fecha", f.get("fecha"));
            fotos.add(m);
        }
        r.put("fotos", fotos);
        r.put("asignacion", asignacionActiva(id));
        if (admin) r.put("solicitud", jdbc.queryForList("select id_asignacion, nombre, motivo, desde from vehiculo_asignaciones where id_vehiculo = ? and estado = 'SOLICITADA' order by desde desc limit 1", id)
                .stream().findFirst().orElse(null));
        if (admin) r.put("asignaciones", jdbc.queryForList("select nombre, nombre_anterior, desde, hasta, devuelto, estado, motivo, km_salida, km_regreso from vehiculo_asignaciones " +
                "where id_vehiculo = ? and estado <> 'SOLICITADA' order by desde desc limit 15", id));
    }

    // Próximo servicio según la última afinación registrada (fecha y km que dio el taller o el Excel)
    private Map<String, Object> proximoServicio(Map<String, Object> v, LocalDate hoy) {
        List<Map<String, Object>> l = jdbc.queryForList("select fecha, km, km_proximo, fecha_proxima from vehiculo_mantenimientos where id_vehiculo = ? and tipo = 'AFINACION' " +
                "order by fecha desc nulls last, id_mantenimiento desc limit 1", num(v.get("id_vehiculo")));
        if (l.isEmpty()) return null;
        Map<String, Object> a = l.get(0), r = new LinkedHashMap<>();
        LocalDate fp = fecha(a.get("fecha_proxima"));
        Integer kp = entero(a.get("km_proximo")), km = entero(v.get("km_actual"));
        r.put("ultimo_fecha", a.get("fecha"));
        r.put("ultimo_km", a.get("km"));
        r.put("fecha_proxima", fp);
        r.put("km_proximo", kp);
        Long dias = fp == null ? null : ChronoUnit.DAYS.between(hoy, fp);
        Integer faltan = kp != null && km != null ? kp - km : null;
        r.put("dias", dias);
        r.put("faltan_km", faltan);
        boolean vencido = (dias != null && dias < 0) || (faltan != null && faltan <= 0);
        boolean pronto = (dias != null && dias <= 30) || (faltan != null && faltan <= 1000);
        r.put("estado", vencido ? "rojo" : pronto ? "ambar" : (dias == null && faltan == null) ? "gris" : "verde");
        return r;
    }

    public Map<String, Object> registrarMantenimiento(Long id, Map<String, Object> d) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        String tipo = txt(d == null ? null : d.get("tipo"));
        if (tipo == null || !TIPOS_MANT.contains(tipo)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige qué se le hizo");
        java.sql.Date f = sqlFecha(d.get("fecha"));
        if (f == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige la fecha");
        if (f.toLocalDate().isAfter(LocalDate.now(MX))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La fecha no puede ser futura");
        Integer km = entero(d.get("km")), kmProx = entero(d.get("km_proximo"));
        if (km != null && (km < 0 || km > 3_000_000)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Kilometraje no válido");
        if (km != null && kmProx != null && kmProx <= km) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El km del próximo servicio debe ser mayor");
        java.sql.Date prox = sqlFecha(d.get("fecha_proxima"));
        java.math.BigDecimal costo = null;
        try { String c = txt(d.get("costo")); if (c != null) costo = new java.math.BigDecimal(c.replaceAll("[^0-9.]", "")); } catch (Exception e) { costo = null; }
        String detalle = corto(txt(d.get("detalle")), 1500);
        String quien = nombreDe(usuarioActual());
        insertarMant(id, tipo, f, km, kmProx, prox, costo, detalle, quien);
        if ("AFINACION".equals(tipo) && km != null) {
            jdbc.update("update vehiculos set servicio_km = ?, servicio_fecha = ?, km_actual = greatest(coalesce(km_actual, 0), ?), fecha_actualizacion = ? where id_vehiculo = ?",
                    km, f, km, ahora(), id);
            quitarPospuesto(id, "servicio");
        } else if (km != null) {
            jdbc.update("update vehiculos set km_actual = greatest(coalesce(km_actual, 0), ?) where id_vehiculo = ?", km, id);
        }
        evento(id, "MANTENIMIENTO", NOMBRES_MANT.get(tipo) + " (" + texto(f.toLocalDate()) + ")" + (detalle != null ? ": " + detalle : ""), quien);
        return ficha(id);
    }

    private void insertarMant(Long id, String tipo, java.sql.Date f, Integer km, Integer kmProx, java.sql.Date prox, java.math.BigDecimal costo, String detalle, String quien) {
        jdbc.update("insert into vehiculo_mantenimientos (id_vehiculo, tipo, fecha, km, km_proximo, fecha_proxima, costo, detalle, quien, fecha_registro) values (?,?,?,?,?,?,?,?,?,?)",
                id, tipo, f, km, kmProx, prox, costo, detalle, corto(quien, 180), ahora());
    }

    // Hoja "Mantenimiento" del Formato Vehicular (la lee la app y manda las filas). Se liga por placas
    // y no repite lo que ya estaba (mismo vehículo, tipo, fecha y texto), así que se puede subir varias veces.
    public Map<String, Object> importarMantenimiento(List<Map<String, Object>> filas) {
        soloAdmin();
        if (filas == null || filas.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El archivo no trae mantenimientos");
        if (filas.size() > 3000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Demasiadas filas");
        String quien = "Formato Vehicular (Excel) · " + nombreDe(usuarioActual());
        Map<String, Long> porPlaca = new HashMap<>();
        for (Map<String, Object> v : jdbc.queryForList("select id_vehiculo, placas from vehiculos where activo"))
            porPlaca.put(String.valueOf(v.get("placas")).toUpperCase().replaceAll("[^A-Z0-9]", ""), num(v.get("id_vehiculo")));
        int nuevos = 0, repetidos = 0;
        Set<String> sinVehiculo = new TreeSet<>();
        Map<Long, Integer> porVehiculo = new HashMap<>();
        for (Map<String, Object> f : filas) {
            String pl = Objects.toString(txt(f.get("placas")), "").toUpperCase().replaceAll("[^A-Z0-9]", "");
            Long id = porPlaca.get(pl);
            if (id == null) { if (!pl.isEmpty()) sinVehiculo.add(Objects.toString(txt(f.get("placas")), pl)); continue; }
            String tipo = txt(f.get("tipo"));
            if (tipo == null || !TIPOS_MANT.contains(tipo)) continue;
            java.sql.Date fecha = sqlFecha(f.get("fecha"));
            String detalle = corto(txt(f.get("detalle")), 1500);
            if (fecha == null && detalle == null) continue;
            Integer ya = jdbc.queryForObject("select count(*) from vehiculo_mantenimientos where id_vehiculo = ? and tipo = ? and fecha is not distinct from ? and coalesce(detalle, '') = coalesce(?, '')",
                    Integer.class, id, tipo, fecha, detalle);
            if (ya != null && ya > 0) { repetidos++; continue; }
            Integer km = entero(f.get("km")), kmProx = entero(f.get("km_proximo"));
            java.math.BigDecimal costo = null;
            try { Object c = f.get("costo"); if (c != null && !String.valueOf(c).isBlank()) costo = new java.math.BigDecimal(String.valueOf(c)); } catch (Exception e) { costo = null; }
            insertarMant(id, tipo, fecha, km, kmProx, "AFINACION".equals(tipo) ? sqlFecha(f.get("fecha_proxima")) : null, costo, detalle, quien);
            // El último servicio sirve para calcular el siguiente (solo si es más reciente que lo que ya se sabía)
            if ("AFINACION".equals(tipo) && km != null) {
                Integer cada = kmProx != null && kmProx > km && kmProx - km >= 1000 && kmProx - km <= 50000 ? kmProx - km : null;
                jdbc.update("update vehiculos set servicio_km = ?, servicio_fecha = coalesce(?, servicio_fecha), servicio_cada_km = coalesce(?, servicio_cada_km), fecha_actualizacion = ? " +
                        "where id_vehiculo = ? and (servicio_km is null or servicio_km <= ?)", km, fecha, cada, ahora(), id, km);
            }
            porVehiculo.merge(id, 1, Integer::sum);
            nuevos++;
        }
        porVehiculo.forEach((id, n) -> evento(id, "MANTENIMIENTO", "Se cargaron " + n + (n == 1 ? " registro" : " registros") + " del Formato Vehicular", quien));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("nuevos", nuevos);
        r.put("repetidos", repetidos);
        r.put("vehiculos", porVehiculo.size());
        r.put("sinVehiculo", new ArrayList<>(sinVehiculo));
        return r;
    }

    // Lo que el taller hizo (botones "¿Qué se le hizo?") también queda en el mantenimiento
    private void mantDesdeTrabajos(Long id, String trabajos, Integer km, String titulo, String quien) {
        if (trabajos == null) return;
        Map<String, Object> v = vehiculo(id);
        java.sql.Date hoy = java.sql.Date.valueOf(LocalDate.now(MX));
        Set<String> tipos = new LinkedHashSet<>();
        for (String t : trabajos.split(",\\s*")) {
            switch (t) {
                case "Servicio", "Aceite", "Afinación" -> tipos.add("AFINACION");
                case "Frenos", "Suspensión" -> tipos.add("FRENOS");
                case "Llantas" -> tipos.add("LLANTAS");
                case "Luces", "Batería" -> tipos.add("ELECTRICO");
                case "Carrocería" -> tipos.add("HOJALATERIA");
                default -> tipos.add("OTRO");
            }
        }
        for (String tipo : tipos) {
            Integer kmProx = null; java.sql.Date prox = null;
            if ("AFINACION".equals(tipo)) {
                int cadaKm = Optional.ofNullable(entero(v.get("servicio_cada_km"))).orElse(10000);
                int cadaMeses = Optional.ofNullable(entero(v.get("servicio_cada_meses"))).orElse(6);
                kmProx = km == null ? null : km + cadaKm;
                prox = java.sql.Date.valueOf(LocalDate.now(MX).plusMonths(cadaMeses));
            }
            insertarMant(id, tipo, hoy, km, kmProx, prox, null, corto((titulo != null ? titulo + ": " : "") + trabajos, 1500), quien);
        }
    }

    public Map<String, Object> borrarMantenimiento(Long idMant) {
        soloAdmin();
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo, tipo, fecha from vehiculo_mantenimientos where id_mantenimiento = ?", idMant);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Ese registro ya no existe");
        jdbc.update("delete from vehiculo_mantenimientos where id_mantenimiento = ?", idMant);
        Long id = num(l.get(0).get("id_vehiculo"));
        evento(id, "MANTENIMIENTO", "Se borró un registro de " + NOMBRES_MANT.getOrDefault(String.valueOf(l.get(0).get("tipo")), "mantenimiento")
                + (fecha(l.get(0).get("fecha")) != null ? " del " + texto(fecha(l.get(0).get("fecha"))) : ""), nombreDe(usuarioActual()));
        return ficha(id);
    }

    // ---- Papeles (PDF o foto). Uno por tipo: el nuevo reemplaza al anterior. ----

    public Map<String, Object> subirDocumento(Long id, String tipo, String vigencia, String nombre, byte[] datos, String contentType) {
        vehiculoVisible(id);
        if (tipo == null || !TIPOS_DOC.contains(tipo)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tipo de papel no válido");
        if (datos == null || datos.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige el archivo");
        if (datos.length > MAX_DOC) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El archivo pesa más de 3 MB. Escanéalo en menor calidad o súbelo como foto.");
        String tipoReal = tipoArchivo(datos);
        if (tipoReal == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Solo se aceptan PDF o fotos (JPG, PNG)");
        // El responsable solo puede subir; reemplazar lo que ya está lo decide el administrador, salvo su licencia
        boolean admin = esAdminFlota();
        if (!admin && !"LICENCIA".equals(tipo)) {
            Integer ya = jdbc.queryForObject("select count(*) from vehiculo_documentos where id_vehiculo = ? and tipo = ?", Integer.class, id, tipo);
            if (ya != null && ya > 0) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Ese papel ya está cargado. Si cambió, avisa al administrador de la flota.");
        }
        String quien = nombreDe(usuarioActual());
        if (!"OTRO".equals(tipo)) jdbc.update("delete from vehiculo_documentos where id_vehiculo = ? and tipo = ?", id, tipo);
        else {
            Integer otros = jdbc.queryForObject("select count(*) from vehiculo_documentos where id_vehiculo = ? and tipo = 'OTRO'", Integer.class, id);
            if (otros != null && otros >= 3) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Ya hay 3 papeles en \"Otro\". Borra uno para subir más.");
        }
        jdbc.update("insert into vehiculo_documentos (id_vehiculo, tipo, nombre, content_type, tamano, contenido, vigencia, quien, fecha) values (?,?,?,?,?,?,?,?,?)",
                id, tipo, corto(nombre, 200), tipoReal, datos.length, datos, sqlFecha(vigencia), corto(quien, 180), ahora());
        evento(id, "DOCUMENTO", "Se cargó: " + nombreDoc(tipo), quien);
        return Map.of("success", true);
    }

    private static String nombreDoc(String tipo) {
        return switch (tipo) {
            case "TARJETA" -> "tarjeta de circulación";
            case "FACTURA" -> "factura del vehículo";
            case "LICENCIA" -> "licencia de manejo";
            case "POLIZA" -> "póliza de seguro";
            case "VERIFICACION" -> "constancia de verificación";
            case "TENENCIA" -> "comprobante de tenencia";
            default -> "otro papel";
        };
    }

    // Se revisa el contenido real, no la extensión que diga el archivo
    private static String tipoArchivo(byte[] b) {
        if (b.length > 4 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F') return "application/pdf";
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "image/png";
        return null;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> leerDocumento(Long idDoc) {
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo, tipo, nombre, content_type, contenido from vehiculo_documentos where id_documento = ?", idDoc);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "El papel ya no existe");
        vehiculoVisible(num(l.get(0).get("id_vehiculo")));
        return l.get(0);
    }

    public Map<String, Object> borrarDocumento(Long idDoc) {
        soloAdmin();
        List<Map<String, Object>> l = jdbc.queryForList("select id_vehiculo, tipo from vehiculo_documentos where id_documento = ?", idDoc);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "El papel ya no existe");
        jdbc.update("delete from vehiculo_documentos where id_documento = ?", idDoc);
        evento(num(l.get(0).get("id_vehiculo")), "DOCUMENTO", "Se borró: " + nombreDoc(String.valueOf(l.get(0).get("tipo"))), nombreDe(usuarioActual()));
        return Map.of("success", true);
    }

    // ---- Fotos de la unidad: 4 lugares fijos; la nueva reemplaza (y borra) a la anterior ----

    public Map<String, Object> subirFotoUnidad(Long id, String posicion, byte[] foto, String tipo) {
        vehiculoVisible(id);
        if (posicion == null || !POSICIONES_FOTO.contains(posicion)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Lado del vehículo no válido");
        if (foto == null || foto.length == 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Toma la foto");
        if (foto.length > 2 * 1024 * 1024) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La foto es demasiado grande");
        String nueva = fotoStorage.guardar("vehiculos/unidad/" + id + "-" + posicion + "-" + UUID.randomUUID().toString().substring(0, 8), foto,
                tipo != null && tipo.startsWith("image/") ? tipo : "image/jpeg");
        List<String> vieja = jdbc.queryForList("select foto_key from vehiculo_fotos where id_vehiculo = ? and posicion = ?", String.class, id, posicion);
        jdbc.update("delete from vehiculo_fotos where id_vehiculo = ? and posicion = ?", id, posicion);
        jdbc.update("insert into vehiculo_fotos (id_vehiculo, posicion, foto_key, quien, fecha) values (?,?,?,?,?)", id, posicion, nueva, corto(nombreDe(usuarioActual()), 180), ahora());
        vieja.forEach(fotoStorage::borrar);
        return Map.of("success", true, "mini", Objects.toString(fotoStorage.urlMini(nueva), ""), "url", Objects.toString(fotoStorage.urlGrande(nueva), ""));
    }

    public Map<String, Object> borrarFotoUnidad(Long id, String posicion) {
        soloAdmin();
        vehiculo(id);
        List<String> vieja = jdbc.queryForList("select foto_key from vehiculo_fotos where id_vehiculo = ? and posicion = ?", String.class, id, posicion);
        jdbc.update("delete from vehiculo_fotos where id_vehiculo = ? and posicion = ?", id, posicion);
        vieja.forEach(fotoStorage::borrar);
        return Map.of("success", true);
    }

    // ---- Préstamos y cambios de responsable al escanear el QR ----

    private Map<String, Object> asignacionActiva(Long id) {
        return jdbc.queryForList("select id_asignacion, id_persona, nombre, id_persona_anterior, nombre_anterior, desde, hasta, motivo, km_salida from vehiculo_asignaciones " +
                "where id_vehiculo = ? and estado = 'ACTIVA' order by desde desc limit 1", id).stream().findFirst().orElse(null);
    }

    // Quien escaneó el QR se lleva la unidad: HOY (hasta las 23:59), DIAS (hasta una fecha) o PERMANENTE (lo confirma el administrador)
    public Map<String, Object> tomar(Long id, Map<String, Object> d) {
        Map<String, Object> v = vehiculo(id);
        Usuario u = usuarioActual();
        Long yo = idPersona(u);
        if (yo == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Tu cuenta no está ligada a tu nombre. Entra a \"Mi vehículo\" y elige quién eres.");
        String qr = txt(d == null ? null : d.get("qr"));
        if (!esAdminFlota() && (qr == null || !qr.equalsIgnoreCase(String.valueOf(v.get("codigo_qr")))))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Escanea el QR del vehículo");
        if (Objects.equals(num(v.get("id_persona_responsable")), yo)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Este vehículo ya está a tu cargo");
        // El titular escanea su propio vehículo mientras alguien lo trae prestado: lo recupera
        Map<String, Object> activa = asignacionActiva(id);
        if (activa != null && Objects.equals(num(activa.get("id_persona_anterior")), yo)) {
            terminarPrestamo(id, v, activa, null, "DEVUELTA", nombreDe(u));
            return Map.of("success", true, "recuperado", true);
        }
        String duracion = Optional.ofNullable(txt(d.get("duracion"))).orElse("HOY");
        String motivo = corto(txt(d.get("motivo")), 300);
        String nombre = nombreDe(u), placas = String.valueOf(v.get("placas"));
        if ("PERMANENTE".equals(duracion)) {
            // Cambio de titular directo: no espera al administrador, solo se le avisa
            Long anterior = activa != null ? num(activa.get("id_persona_anterior")) : num(v.get("id_persona_responsable"));
            Object anteriorNombre = activa != null ? activa.get("nombre_anterior") : v.get("responsable_nombre");
            if (activa != null) jdbc.update("update vehiculo_asignaciones set estado = 'CERRADA', devuelto = ?, km_regreso = ? where id_asignacion = ?",
                    ahora(), entero(v.get("km_actual")), num(activa.get("id_asignacion")));
            jdbc.update("update vehiculo_asignaciones set estado = 'RECHAZADA' where id_vehiculo = ? and estado = 'SOLICITADA'", id);
            jdbc.update("insert into vehiculo_asignaciones (id_vehiculo, id_persona, nombre, id_persona_anterior, nombre_anterior, desde, motivo, km_salida, estado, quien) values (?,?,?,?,?,?,?,?,?,?)",
                    id, yo, corto(nombre, 180), anterior, anteriorNombre, ahora(), motivo, entero(v.get("km_actual")), "PERMANENTE", corto(nombre, 180));
            jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = ?, fecha_actualizacion = ? where id_vehiculo = ?", yo, corto(nombre, 180), ahora(), id);
            evento(id, "RESPONSABLE", "Nuevo titular: " + nombre + (anteriorNombre != null ? " (antes " + anteriorNombre + ")" : "") + (motivo != null ? " · " + motivo : ""), nombre);
            avisarAdmins("🔑 " + placas + ": nuevo titular", nombre + " ahora es el titular" + (anteriorNombre != null ? " (antes " + anteriorNombre + ")" : "") + ".", "asig-" + id);
            if (anterior != null && !anterior.equals(yo))
                avisarPersona(anterior, "🔑 " + placas + " cambió de titular", "Ahora lo tiene " + primerNombre(nombre) + ". Si no es correcto, avisa al administrador.", "asig-" + id);
            return Map.of("success", true, "titular", true);
        }
        LocalDateTime hasta;
        LocalDate hoy = LocalDate.now(MX);
        if ("DIAS".equals(duracion)) {
            LocalDate f = fecha(txt(d.get("hasta")));
            if (f == null || f.isBefore(hoy)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige hasta qué día lo traes");
            if (f.isAfter(hoy.plusDays(30))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Un préstamo es de máximo 30 días. Si te lo asignaron, elige \"Me lo asignaron\".");
            hasta = f.atTime(23, 59, 59);
        } else hasta = hoy.atTime(23, 59, 59);
        prestar(id, v, yo, nombre, hasta, motivo, nombre);
        avisarAdmins("🔑 " + placas + " lo trae " + primerNombre(nombre), "Hasta " + textoHasta(hasta) + (motivo != null ? " · " + motivo : ""), "asig-" + id);
        return Map.of("success", true, "hasta", Timestamp.valueOf(hasta));
    }

    private void prestar(Long id, Map<String, Object> v, Long persona, String nombre, LocalDateTime hasta, String motivo, String quien) {
        // Si ya estaba prestado, el titular sigue siendo el original (al terminar regresa a él)
        Map<String, Object> previa = asignacionActiva(id);
        Long titular = previa != null ? num(previa.get("id_persona_anterior")) : num(v.get("id_persona_responsable"));
        Object titularNombre = previa != null ? previa.get("nombre_anterior") : v.get("responsable_nombre");
        if (previa != null) jdbc.update("update vehiculo_asignaciones set estado = 'DEVUELTA', devuelto = ?, km_regreso = ? where id_asignacion = ?",
                ahora(), entero(v.get("km_actual")), num(previa.get("id_asignacion")));
        jdbc.update("insert into vehiculo_asignaciones (id_vehiculo, id_persona, nombre, id_persona_anterior, nombre_anterior, desde, hasta, motivo, km_salida, estado, quien) values (?,?,?,?,?,?,?,?,?,?,?)",
                id, persona, corto(nombre, 180), titular, titularNombre, ahora(), Timestamp.valueOf(hasta), motivo, entero(v.get("km_actual")), "ACTIVA", corto(quien, 180));
        jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = ?, fecha_actualizacion = ? where id_vehiculo = ?", persona, corto(nombre, 180), ahora(), id);
        evento(id, "PRESTAMO", "Lo trae " + nombre + " hasta " + textoHasta(hasta) + (motivo != null ? " (" + motivo + ")" : ""), quien);
        if (titular != null && !titular.equals(persona))
            avisarPersona(titular, "🔑 Tu vehículo " + v.get("placas"), "Lo trae " + primerNombre(nombre) + " hasta " + textoHasta(hasta) + ".", "asig-" + id);
    }

    // Entregar: regresa al titular. Lo hace quien lo trae o el administrador.
    public Map<String, Object> devolver(Long id, Map<String, Object> d) {
        Map<String, Object> v = vehiculo(id);
        Map<String, Object> a = asignacionActiva(id);
        if (a == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "Este vehículo no está prestado");
        Usuario u = usuarioActual();
        if (!esAdminFlota() && !Objects.equals(num(a.get("id_persona")), idPersona(u))) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Solo quien lo trae puede entregarlo");
        Integer km = entero(d == null ? null : d.get("km"));
        Integer actual = entero(v.get("km_actual"));
        if (km != null && actual != null && km < actual) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "El kilometraje no puede ser menor que el último reportado (" + fmt(actual) + " km)");
        terminarPrestamo(id, v, a, km, "DEVUELTA", nombreDe(u));
        return Map.of("success", true);
    }

    private void terminarPrestamo(Long id, Map<String, Object> v, Map<String, Object> a, Integer km, String estado, String quien) {
        Integer kmFin = km != null ? km : entero(v.get("km_actual"));
        jdbc.update("update vehiculo_asignaciones set estado = ?, devuelto = ?, km_regreso = ? where id_asignacion = ?", estado, ahora(), kmFin, num(a.get("id_asignacion")));
        Long titular = num(a.get("id_persona_anterior"));
        jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = ?, fecha_actualizacion = ? where id_vehiculo = ?", titular, a.get("nombre_anterior"), ahora(), id);
        if (km != null) jdbc.update("update vehiculos set km_actual = greatest(coalesce(km_actual, 0), ?), km_fecha = ? where id_vehiculo = ?", km, ahora(), id);
        Integer recorrido = kmFin != null && entero(a.get("km_salida")) != null ? kmFin - entero(a.get("km_salida")) : null;
        evento(id, "PRESTAMO", ("VENCIDA".equals(estado) ? "Se terminó el préstamo de " : "Entregó ") + a.get("nombre")
                + (recorrido != null && recorrido > 0 ? " · recorrió " + fmt(recorrido) + " km" : "")
                + (a.get("nombre_anterior") != null ? ". Regresa a " + a.get("nombre_anterior") : ""), quien);
        if (titular != null) avisarPersona(titular, "🔑 Tu vehículo " + v.get("placas") + " regresó contigo", "Lo entregó " + primerNombre(String.valueOf(a.get("nombre"))) + ".", "asig-" + id);
    }

    // Administrador: confirma o rechaza a quien pidió quedarse con el vehículo
    public Map<String, Object> decidirSolicitud(Long idAsig, boolean aceptar) {
        soloAdmin();
        List<Map<String, Object>> l = jdbc.queryForList("select * from vehiculo_asignaciones where id_asignacion = ? and estado = 'SOLICITADA'", idAsig);
        if (l.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "Esa solicitud ya se atendió");
        Map<String, Object> s = l.get(0);
        Long id = num(s.get("id_vehiculo"));
        Map<String, Object> v = vehiculo(id);
        String quien = nombreDe(usuarioActual());
        if (!aceptar) {
            jdbc.update("update vehiculo_asignaciones set estado = 'RECHAZADA' where id_asignacion = ?", idAsig);
            evento(id, "RESPONSABLE", "No se aceptó el cambio a " + s.get("nombre"), quien);
            avisarPersona(num(s.get("id_persona")), "🔑 " + v.get("placas"), "El administrador no confirmó el cambio de responsable.", "asig-" + id);
            return Map.of("success", true);
        }
        Map<String, Object> a = asignacionActiva(id);
        if (a != null) jdbc.update("update vehiculo_asignaciones set estado = 'CERRADA', devuelto = ? where id_asignacion = ?", ahora(), num(a.get("id_asignacion")));
        jdbc.update("update vehiculo_asignaciones set estado = 'PERMANENTE', km_salida = ? where id_asignacion = ?", entero(v.get("km_actual")), idAsig);
        jdbc.update("update vehiculos set id_persona_responsable = ?, responsable_nombre = ?, fecha_actualizacion = ? where id_vehiculo = ?", num(s.get("id_persona")), s.get("nombre"), ahora(), id);
        evento(id, "RESPONSABLE", "Nuevo responsable: " + s.get("nombre"), quien);
        avisarPersona(num(s.get("id_persona")), "🔑 " + v.get("placas") + " ya es tuyo", "Ahora eres el responsable. Haz su Pit Stop cada semana.", "asig-" + id);
        return Map.of("success", true);
    }

    // Cada 15 minutos: los préstamos que ya pasaron su hora regresan solos al titular
    @Scheduled(cron = "0 */15 * * * *", zone = "America/Mexico_City")
    public void vencerPrestamos() {
        try {
            for (Map<String, Object> a : jdbc.queryForList("select * from vehiculo_asignaciones where estado = 'ACTIVA' and hasta is not null and hasta < ?", ahora())) {
                Long id = num(a.get("id_vehiculo"));
                List<Map<String, Object>> v = jdbc.queryForList("select * from vehiculos where id_vehiculo = ?", id);
                if (v.isEmpty()) continue;
                terminarPrestamo(id, v.get(0), a, null, "VENCIDA", "DOZZER");
                avisarPersona(num(a.get("id_persona")), "🔑 Terminó tu préstamo de " + v.get(0).get("placas"), "Si todavía lo traes, vuelve a escanear su QR.", "asig-" + id);
            }
        } catch (Exception e) { log.warn("No se pudieron cerrar los préstamos vencidos: {}", e.getMessage()); }
    }

    // Administrador: cambio de responsable por un tiempo (préstamo) desde la ficha
    public Map<String, Object> prestarAdmin(Long id, Long persona, String hastaTxt, String motivo) {
        soloAdmin();
        Map<String, Object> v = vehiculo(id);
        if (persona == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige a quién se lo prestas");
        String nombre = personaRepository.findById(persona).map(Persona::getNombreCompleto).orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "La persona no existe"));
        LocalDate f = fecha(hastaTxt);
        LocalDate hoy = LocalDate.now(MX);
        if (f == null || f.isBefore(hoy) || f.isAfter(hoy.plusDays(90))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige hasta cuándo (máximo 90 días)");
        prestar(id, v, persona, nombre, f.atTime(23, 59, 59), corto(motivo, 300), nombreDe(usuarioActual()));
        avisarPersona(persona, "🔑 Te prestaron " + v.get("placas"), "Hasta " + textoHasta(f.atTime(23, 59, 59)) + ". Haz su Pit Stop antes de salir.", "asig-" + id);
        return ficha(id);
    }

    // Cambio de responsable definitivo: cierra cualquier préstamo o solicitud abiertos
    private void cerrarAsignaciones(Long id) {
        jdbc.update("update vehiculo_asignaciones set estado = 'CERRADA', devuelto = ? where id_vehiculo = ? and estado = 'ACTIVA'", ahora(), id);
        jdbc.update("update vehiculo_asignaciones set estado = 'RECHAZADA' where id_vehiculo = ? and estado = 'SOLICITADA'", id);
    }

    private void avisarPersona(Long persona, String titulo, String cuerpo, String etiqueta) {
        if (persona == null) return;
        Set<Long> ids = new HashSet<>(jdbc.queryForList("select id_usuario from usuarios where id_persona = ? and activo", Long.class, persona));
        if (!ids.isEmpty()) push.enviarDespues(ids, titulo, cuerpo, "/?ir=vehiculo", etiqueta);
    }

    private static String textoHasta(LocalDateTime h) {
        LocalDate hoy = LocalDate.now(MX);
        if (h.toLocalDate().equals(hoy)) return "hoy a las " + String.format("%02d:%02d", h.getHour(), h.getMinute());
        return texto(h.toLocalDate());
    }

    // ===================== Utilidades =====================

    private void evento(Long id, String tipo, String texto, String quien) {
        jdbc.update("insert into vehiculo_historial (id_vehiculo, fecha, tipo, texto, quien) values (?,?,?,?,?)", id, ahora(), tipo, corto(texto, 500), corto(quien, 180));
    }

    private static String semana(LocalDateTime f) {
        return f.get(IsoFields.WEEK_BASED_YEAR) + "-W" + String.format("%02d", f.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
    }

    private static Timestamp ahora() { return Timestamp.valueOf(LocalDateTime.now(MX)); }

    private static Map<?, ?> leer(Object json) {
        if (json == null) return Map.of();
        try { Object o = JSON.readValue(String.valueOf(json), Object.class); return o instanceof Map<?, ?> m ? m : Map.of(); }
        catch (Exception e) { return Map.of(); }
    }

    private static String trabajos(Object o) {
        if (o == null) return null;
        Set<String> validos = Set.of("Servicio", "Aceite", "Frenos", "Llantas", "Afinación", "Luces", "Batería", "Suspensión", "Carrocería", "Otro");
        List<String> l = new ArrayList<>();
        if (o instanceof Collection<?> c) for (Object x : c) { String s = String.valueOf(x); if (validos.contains(s)) l.add(s); }
        return l.isEmpty() ? null : String.join(", ", l);
    }

    private static String temporal() {
        String letras = "ABCDEFGHJKMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz", nums = "23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder b = new StringBuilder("Dz");
        for (int i = 0; i < 4; i++) b.append(letras.charAt(r.nextInt(letras.length())));
        for (int i = 0; i < 4; i++) b.append(nums.charAt(r.nextInt(nums.length())));
        return b.toString();
    }

    private static String primerNombre(String n) {
        if (n == null || n.isBlank()) return "";
        return Arrays.stream(n.trim().toLowerCase().split("\\s+")).map(w -> w.substring(0, 1).toUpperCase() + w.substring(1)).collect(Collectors.joining(" "));
    }

    // "RAYMUNDO VILCHIS MUÑOZ" y "VILCHIS MUÑOZ RAYMUNDO" son la misma persona
    private static String firma(String nombre) {
        return Arrays.stream(norm(nombre).split("\\s+")).filter(s -> !s.isBlank()).sorted().collect(Collectors.joining(" "));
    }

    private static String norm(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toUpperCase().replaceAll("[^A-Z0-9 ]", " ").replaceAll("\\s+", " ").trim();
    }

    private static String placa(String s) {
        if (s == null) return null;
        String t = s.trim().toUpperCase().replaceAll("\\s+", "");
        return t.isEmpty() ? null : corto(t, 20);
    }

    private static String economico(String s) {
        if (s == null) return null;
        String t = s.trim().toUpperCase().replace('.', '-');
        return t.isEmpty() || t.equals("S/N") || t.equals("SN") ? null : corto(t, 20);
    }

    private static String txt(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static String corto(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static Long num(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try { return Long.valueOf(String.valueOf(o).trim()); } catch (Exception e) { return null; }
    }

    private static Long largo(Object o) { return num(txt(o)); }

    private static Integer entero(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try { String s = String.valueOf(o).trim().replace(",", ""); return s.isEmpty() ? null : (int) Math.round(Double.parseDouble(s)); } catch (Exception e) { return null; }
    }

    private static int nz(Integer i) { return i == null ? 0 : i; }

    private static LocalDate fecha(Object o) {
        if (o == null) return null;
        if (o instanceof java.sql.Date d) return d.toLocalDate();
        if (o instanceof LocalDate d) return d;
        if (o instanceof Timestamp t) return t.toLocalDateTime().toLocalDate();
        try { return LocalDate.parse(String.valueOf(o).trim().substring(0, 10)); } catch (Exception e) { return null; }
    }

    private static java.sql.Date sqlFecha(Object o) {
        LocalDate d = fecha(txt(o));
        return d == null ? null : java.sql.Date.valueOf(d);
    }

    private static LocalDateTime fechaHora(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp t) return t.toLocalDateTime();
        if (o instanceof LocalDateTime t) return t;
        try { return LocalDateTime.parse(String.valueOf(o).replace(' ', 'T')); } catch (Exception e) { return null; }
    }

    private static String dias(long d) { return d == 1 ? "1 día" : d + " días"; }

    private static String fmt(Integer n) { return n == null ? "—" : String.format(Locale.US, "%,d", n); }

    private static final String[] MESES = {"ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic"};

    private static String texto(LocalDate d) {
        return d == null ? "—" : d.getDayOfMonth() + " " + MESES[d.getMonthValue() - 1] + " " + d.getYear();
    }
}
