package com.mvuzo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A pretend SimplePay for the tests, on a port of its own. Its answers have the same shape as the real ones
 * (amounts as text, "success" as text, every company and employee inside a wrapper). Its tax is made up.
 */
class FakeSimplePay {
    static final String KEY = "test-simplepay-key";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;

    // What the tests set up or look at
    final List<String> employees = new ArrayList<>();
    final Map<Long, String> slipDates = new HashMap<>();
    final Map<Long, Boolean> finalised = new HashMap<>();
    final Map<Long, Map<String, String>> regular = new HashMap<>();
    final Map<Long, Map<String, String>> onSlip = new HashMap<>();
    boolean working;
    String refuse;
    int status = 200;
    int requests;

    FakeSimplePay() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1", this::answer);
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"; }

    // Back to an empty company before each test
    void clear() {
        employees.clear(); slipDates.clear(); finalised.clear(); regular.clear(); onSlip.clear();
        working = false; refuse = null; status = 200; requests = 0;
    }

    // Add an employee (wave 1 = monthly, 2 = weekly) with one open payslip. The payslip's number is the employee's + 1000.
    void employee(long id, String first, String last, int wave, String slipDate) {
        employees.add("{\"employee\":{\"id\":%d,\"number\":\"%04d\",\"first_name\":\"%s\",\"last_name\":\"%s\",\"wave_id\":%d}}"
                .formatted(id, id, first, last, wave));
        slipDates.put(id + 1000, slipDate);
    }

    private void answer(HttpExchange x) throws IOException {
        requests++;
        String path = x.getRequestURI().getPath().substring(3);
        String body;
        int code = status;
        if (!KEY.equals(x.getRequestHeaders().getFirst("Authorization"))) {
            code = 401;
            body = "{\"message\":\"API User is not authorized or does not exist.\"}";
        } else if (status != 200) {
            body = "{\"message\":\"broken\"}";
        } else if (path.equals("/clients/")) {
            body = "[{\"client\":{\"id\":77,\"name\":\"Demo Company\"}}]";
        } else if (path.equals("/clients/77/waves")) {
            body = "[{\"wave\":{\"id\":1,\"frequency\":\"monthly\"}},{\"wave\":{\"id\":2,\"frequency\":\"weekly\"}}]";
        } else if (path.equals("/clients/77/employees")) {
            body = "[" + String.join(",", employees) + "]";
        } else if (path.equals("/clients/77/bulk_input")) {
            body = bulk(json.readTree(x.getRequestBody()));
        } else if (path.matches("/employees/\\d+/payslips")) {
            long slip = Long.parseLong(path.split("/")[2]) + 1000;
            body = "[{\"id\":%d,\"date\":\"%s\",\"special\":false,\"finalised\":%b,\"dirty\":%b}]"
                    .formatted(slip, slipDates.get(slip), finalised.getOrDefault(slip, false), working);
        } else if (path.matches("/payslips/\\d+")) {
            body = slip(Long.parseLong(path.split("/")[2]));
        } else {
            code = 404;
            body = "{\"message\":\"not found\"}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        x.sendResponseHeaders(code, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    // Save each change, unless the test told us to refuse one of its fields
    private String bulk(JsonNode request) {
        List<String> answers = new ArrayList<>();
        for (JsonNode e : request.path("entities")) {
            Map<String, String> inputs = new HashMap<>();
            e.path("attributes").fields().forEachRemaining(f -> inputs.put(f.getKey(), f.getValue().asText()));
            String slip = e.has("payslip_id") ? ",\"payslip_id\":\"" + e.path("payslip_id").asText() + "\"" : "";
            String id = e.path("id").asText();
            if (refuse != null && inputs.containsKey(refuse)) {
                answers.add("{\"id\":\"%s\"%s,\"success\":\"false\",\"message\":\"failed to save\",\"errors\":{\"%s\":\"Not allowed here\"}}"
                        .formatted(id, slip, refuse));
                continue;
            }
            if (slip.isEmpty()) regular.computeIfAbsent(Long.parseLong(id), k -> new HashMap<>()).putAll(inputs);
            else onSlip.computeIfAbsent(e.path("payslip_id").asLong(), k -> new HashMap<>()).putAll(inputs);
            answers.add("{\"id\":\"%s\"%s,\"success\":\"true\",\"message\":\"saved\"}".formatted(id, slip));
        }
        return "[" + String.join(",", answers) + "]";
    }

    // A payslip: hours at the rate (Sundays double), no income tax, 1% UIF, less what was paid early
    private String slip(long id) {
        Map<String, String> in = onSlip.getOrDefault(id, Map.of());
        double rate = Double.parseDouble(regular.getOrDefault(id - 1000, Map.of()).getOrDefault("calc.basic_salary.normal_rate_input", "0"));
        double gross = rate * (n(in, "calc.basic_salary.normal_hours_input") + 2 * n(in, "calc.basic_salary.sunday_hours_input"))
                + n(in, "calc.extra_pay.amount");
        double uif = gross / 100, early = n(in, "calc.repayment_of_advance.amount");
        return String.format(java.util.Locale.ROOT, "{\"income\":[[\"basic_salary\",\"%1$.2f\"],[\"total\",\"%1$.2f\"]],\"deduction\":[[\"uif_self\",\"%2$.2f\"],"
                + "[\"repayment_of_advance\",\"%3$.2f\"],[\"total\",\"%4$.2f\"]],\"grand_total\":[[\"nett_pay\",\"%5$.2f\"]]}",
                gross, uif, early, uif + early, gross - uif - early);
    }

    private static double n(Map<String, String> in, String name) { return Double.parseDouble(in.getOrDefault(name, "0")); }
}
