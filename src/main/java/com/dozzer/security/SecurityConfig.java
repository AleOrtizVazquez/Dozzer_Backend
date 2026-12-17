package com.dozzer.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

 // Tiene el rol SOLO_VEHICULOS y no es administrador
 static boolean soloVehiculos(org.springframework.security.core.Authentication a) {
  boolean solo = false, admin = false;
  for (var g : a.getAuthorities()) {
   if ("ROLE_SOLO_VEHICULOS".equals(g.getAuthority())) solo = true;
   if ("ROLE_ADMIN".equals(g.getAuthority())) admin = true;
  }
  return solo && !admin;
 }

 @Bean
 public PasswordEncoder passwordEncoder() {
  return new BCryptPasswordEncoder();
 }

 @Bean
 public SecurityFilterChain filterChain(
         HttpSecurity http,
         JwtFilter jwt,
         @Value("${app.cors.allowed-origin}") String origin) throws Exception {

  http.csrf(c->c.disable())
          .cors(c->c.configurationSource(r->{
           CorsConfiguration x=new CorsConfiguration();
           // Admite varias direcciones separadas por coma (ej. localhost y la IP de la red local)
           x.setAllowedOrigins(java.util.Arrays.stream(origin.split(","))
                   .map(String::trim).filter(o -> !o.isEmpty()).toList());
           x.setAllowedMethods(List.of("GET","POST","PUT","DELETE","OPTIONS"));
           x.setAllowedHeaders(List.of("*"));
           x.setAllowCredentials(true);
           return x;
          }))
          .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
          .authorizeHttpRequests(a->a
                  .requestMatchers("/api/auth/login", "/api/auth/recuperar-password", "/api/salud", "/api/publico/**").permitAll()
                  // Usuarios "solo vehículos": no consultan nada de Bienes (un administrador sí)
                  .requestMatchers("/api/bienes/**", "/api/actualizacion/**", "/api/calibraciones/**", "/api/documentos/**",
                          "/api/etiquetas/**", "/api/levantamientos/**", "/api/requisiciones/**", "/api/solicitudes-bienes/**",
                          "/api/resguardos/**")
                  .access((auth, ctx) -> new org.springframework.security.authorization.AuthorizationDecision(
                          auth.get() != null && auth.get().isAuthenticated() && !soloVehiculos(auth.get())))
                  .anyRequest().authenticated()
          )
          .addFilterBefore(jwt,UsernamePasswordAuthenticationFilter.class);

  return http.build();
 }
}