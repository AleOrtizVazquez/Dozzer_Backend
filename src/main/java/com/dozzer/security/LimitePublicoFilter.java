package com.dozzer.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

// Lo que llega sin usuario no puede pesar más de 1.5 MB (el servidor tiene poca memoria)
@Component
public class LimitePublicoFilter extends OncePerRequestFilter {

    private static final long MAXIMO = 1_500_000;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return !req.getRequestURI().startsWith("/api/publico/") || !"POST".equalsIgnoreCase(req.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        long n = req.getContentLengthLong();
        if (n < 0 || n > MAXIMO) {
            res.setStatus(n < 0 ? HttpServletResponse.SC_LENGTH_REQUIRED : HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        chain.doFilter(req, res);
    }
}
