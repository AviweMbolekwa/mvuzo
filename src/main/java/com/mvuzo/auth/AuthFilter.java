package com.mvuzo.auth;

import com.mvuzo.employer.Directory;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Employer endpoints need the X-Api-Key header. Worker endpoints need "Authorization: Bearer".
 * The resolved ids are put on the request as attributes for controllers to read.
 */
@Component
public class AuthFilter extends OncePerRequestFilter {
    public static final String EMPLOYER_ID = "employerId";
    public static final String WORKER_ID = "workerId";

    private final Directory directory;

    public AuthFilter(Directory directory) {
        this.directory = directory;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI();
        if (path.startsWith("/api/employer/")) {
            String key = req.getHeader("X-Api-Key");
            UUID employerId = key == null || key.isBlank() ? null : directory.employerIdForApiKey(key.trim());
            if (employerId == null) {
                deny(res, "Send a valid employer key in the X-Api-Key header");
                return;
            }
            req.setAttribute(EMPLOYER_ID, employerId);
        } else if (path.startsWith("/api/worker/")) {
            String header = req.getHeader("Authorization");
            Directory.Worker worker = header == null || !header.startsWith("Bearer ")
                    ? null : directory.workerForToken(header.substring(7).trim());
            if (worker == null) {
                deny(res, "Send a valid worker token as 'Authorization: Bearer <token>'");
                return;
            }
            req.setAttribute(WORKER_ID, worker.id());
            req.setAttribute(EMPLOYER_ID, worker.employerId());
        }
        chain.doFilter(req, res);
    }

    private static void deny(HttpServletResponse res, String message) throws IOException {
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"" + message.replace("\"", "'") + "\"}");
    }
}
