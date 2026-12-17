package com.dozzer.repository;



import com.dozzer.entity.Bien;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface BienRepository extends JpaRepository<Bien, Long> {

    // Consultar todos los bienes activos con sus catálogos en una sola consulta
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "clasificacion", "subcategoria", "marca", "color",
            "ubicacion", "ubicacion.sede", "responsableArea", "usuarioDirecto"
    })
    List<Bien> findByActivoTrueOrderByIdBienDesc();

    // Bienes activos a cargo de una persona (usuario directo), para su resguardo individual
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {
            "marca", "ubicacion", "ubicacion.sede", "usuarioDirecto"
    })
    List<Bien> findByActivoTrueAndUsuarioDirecto_IdPersona(Long idPersona);

    // Consultar un bien activo por ID
    Optional<Bien> findByIdBienAndActivoTrue(Long idBien);

    // Bien activo con esa etiqueta pegada
    Optional<Bien> findByEtiquetaAndActivoTrue(String etiqueta);

    // Buscar un bien por su clave
    Optional<Bien> findByClave(String clave);

    // Verificar si existe una clave
    boolean existsByClave(String clave);

    // Claves que empiezan con el prefijo de la sede (para proponer la siguiente)
    List<Bien> findByClaveStartingWithIgnoreCase(String prefijo);

    // Verificar si una clave pertenece a otro bien
    boolean existsByClaveAndIdBienNot(String clave, Long idBien);

    // Buscar bienes por clasificación
    List<Bien> findByClasificacion_IdClasificacionAndActivoTrue(
            Long idClasificacion
    );

    // Buscar bienes por ubicación
    // Bienes de una sede directo en la base (antes se traian todos y se filtraban)
    List<Bien> findByActivoTrueAndUbicacion_Sede_IdSedeOrderByIdBienDesc(Long idSede);

    long countByActivoTrueAndUbicacion_Sede_IdSede(Long idSede);

    List<Bien> findByUbicacion_IdUbicacionAndActivoTrue(
            Long idUbicacion
    );

}
