package com.mvuzo.auth;

import com.mvuzo.config.MvuzoProperties;
import com.mvuzo.employer.Directory;
import com.mvuzo.funding.FundingService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Employer endpoints need the X-Api-Key header. Worker endpoints need "Authorization: Bearer".
 * Lender endpoints need X-Lender-Key, and staff endpoints X-Staff-Key.
 * The resolved ids are put on the request as attributes for controllers to read.
 */
// A filter runs before every request reaches a controller, like a guard at the door
@Component
public class AuthFilter extends OncePerRequestFilter {
    // The names under which we store who is asking, so controllers can read them
    public static final String EMPLOYER_ID = "employerId";
    public static final String WORKER_ID = "workerId";
    public static final String LENDER_ID = "lenderId";
    public static final String STAFF = "staff";

    private final Directory directory;
    private final FundingService funding;
    private final MvuzoProperties props;

    public AuthFilter(Directory directory, FundingService funding, MvuzoProperties props) {
        this.directory = directory;
        this.funding = funding;
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        // The address being asked for, such as /api/employer/dashboard
        String path = req.getRequestURI();
        if (path.startsWith("/api/employer/")) {
            // Employer pages: look up which employer this key belongs to
            String key = req.getHeader("X-Api-Key");
            UUID employerId = key == null || key.isBlank() ? null : directory.employerIdForApiKey(key.trim());
            // No key, or a key we don't know: turn the request away
            if (employerId == null) {
                deny(res, "Send a valid employer key in the X-Api-Key header");
                return;
            }
            // Remember who is asking, for the controller
            req.setAttribute(EMPLOYER_ID, employerId);
        } else if (path.startsWith("/api/worker/")) {
            // Worker app: the token comes as "Authorization: Bearer <token>"
            String header = req.getHeader("Authorization");
            // Cut off the word "Bearer " (7 characters) and look up the worker
            Directory.Worker worker = header == null || !header.startsWith("Bearer ")
                    ? null : directory.workerForToken(header.substring(7).trim());
            // No token, or one we don't know: turn the request away
            if (worker == null) {
                deny(res, "Send a valid worker token as 'Authorization: Bearer <token>'");
                return;
            }
            // Remember which worker is asking, and which employer they work for
            req.setAttribute(WORKER_ID, worker.id());
            req.setAttribute(EMPLOYER_ID, worker.employerId());
        } else if (path.startsWith("/api/lender/")) {
            // Lender page: look up which lender this key belongs to
            String key = req.getHeader("X-Lender-Key");
            UUID lenderId = key == null || key.isBlank() ? null : funding.lenderIdForKey(key.trim());
            if (lenderId == null) {
                deny(res, "Send a valid lender key in the X-Lender-Key header");
                return;
            }
            req.setAttribute(LENDER_ID, lenderId);
        } else if (path.startsWith("/api/staff/")) {
            // Mvuzo staff: one key from the server's settings. With no key set, nobody gets in.
            String key = req.getHeader("X-Staff-Key");
            if (props.staffKey() == null || props.staffKey().isBlank() || key == null || !sameKey(key, props.staffKey())) {
                deny(res, "Send a valid staff key in the X-Staff-Key header");
                return;
            }
            req.setAttribute(STAFF, true);
        }
        // Let the request carry on to the controller (other addresses, like the pages, need no key)
        chain.doFilter(req, res);
    }

    // Compare two keys in the same time however much of them matches, so a guess can't be improved by timing it
    private static boolean sameKey(String given, String expected) {
        return MessageDigest.isEqual(given.trim().getBytes(StandardCharsets.UTF_8),
                expected.getBytes(StandardCharsets.UTF_8));
    }

    // Answer with 401 Unauthorized and a short JSON message
    private static void deny(HttpServletResponse res, String message) throws IOException {
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"unauthorized\",\"message\":\"" + message.replace("\"", "'") + "\"}");
    }
}
