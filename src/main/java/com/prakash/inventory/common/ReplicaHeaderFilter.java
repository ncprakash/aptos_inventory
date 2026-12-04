package com.prakash.inventory.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Adds "X-Replica: app1" (or app2) to every response, so when we call through
 * Nginx we can SEE that both replicas are serving traffic.
 */
@Component
public class ReplicaHeaderFilter extends OncePerRequestFilter {

    private final String replicaName;

    public ReplicaHeaderFilter(@Value("${app.replica-name:local}") String replicaName) {
        this.replicaName = replicaName;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        response.setHeader("X-Replica", replicaName);
        chain.doFilter(request, response);
    }
}
