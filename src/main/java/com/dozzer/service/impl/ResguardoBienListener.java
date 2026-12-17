package com.dozzer.service.impl;

import com.dozzer.entity.Bien;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostRemove;
import jakarta.persistence.PostUpdate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashSet;
import java.util.Set;

// Vigila los bienes: cuando uno se da de alta, se da de baja o cambia de usuario directo (desde cualquier
// pantalla: alta, transferencia, Actualizar, levantamiento, carga masiva...), al confirmarse el cambio en la
// base se pone al día el resguardo individual de las personas afectadas.
@Component
public class ResguardoBienListener implements ApplicationContextAware {

    private static final Logger log = LoggerFactory.getLogger(ResguardoBienListener.class);
    private static final Object CLAVE = new Object();
    private static ApplicationContext contexto;

    @Override
    public void setApplicationContext(ApplicationContext ctx) throws BeansException {
        contexto = ctx;
    }

    @PostLoad
    public void alCargar(Bien b) {
        b.setPersonaCargada(persona(b));
    }

    @PostPersist
    @PostUpdate
    @PostRemove
    public void alCambiar(Bien b) {
        Long antes = b.getPersonaCargada(), ahora = persona(b);
        b.setPersonaCargada(ahora);
        registrar(antes);
        registrar(ahora);
    }

    private static Long persona(Bien b) {
        try {
            return b.getUsuarioDirecto() != null ? b.getUsuarioDirecto().getIdPersona() : null;
        } catch (Exception e) {
            return null;
        }
    }

    // Junta las personas de toda la transacción y las actualiza una sola vez al confirmarse
    @SuppressWarnings("unchecked")
    private static void registrar(Long idPersona) {
        if (idPersona == null || contexto == null || !TransactionSynchronizationManager.isSynchronizationActive()) return;
        Set<Long> pendientes = (Set<Long>) TransactionSynchronizationManager.getResource(CLAVE);
        if (pendientes == null) {
            Set<Long> nuevas = new LinkedHashSet<>();
            TransactionSynchronizationManager.bindResource(CLAVE, nuevas);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(CLAVE);
                    if (status != STATUS_COMMITTED || nuevas.isEmpty()) return;
                    try {
                        contexto.getBean(ResguardoService.class).sincronizar(new LinkedHashSet<>(nuevas));
                    } catch (Exception e) {
                        log.warn("No se pudo actualizar el resguardo de las personas {}", nuevas, e);
                    }
                }
            });
            pendientes = nuevas;
        }
        pendientes.add(idPersona);
    }
}
