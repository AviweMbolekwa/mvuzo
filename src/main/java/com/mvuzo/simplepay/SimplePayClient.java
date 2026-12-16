package com.mvuzo.simplepay;

import com.fasterxml.jackson.databind.JsonNode;
import com.mvuzo.common.ApiException;
import com.mvuzo.common.Money;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Talks to SimplePay's API. Everything here is one web request and the reading of its answer. */
@Component
public class SimplePayClient {
    private static final Logger log = LoggerFactory.getLogger(SimplePayClient.class);

    // A company at SimplePay
    public record Company(long id, String name) {}

    // An employee at SimplePay (monthly = paid once a month, the only kind Mvuzo can send to)
    public record Employee(long id, String number, String firstName, String lastName, boolean monthly) {
        public String fullName() { return (firstName + " " + lastName).trim(); }
    }

    // One payslip in an employee's list. working = SimplePay hasn't worked out its latest figures.
    public record Slip(long id, LocalDate date, boolean special, boolean finalised, boolean working) {}

    // The figures on one payslip. gross = everything the employer pays, so net pay plus all deductions;
    // earlyPay = taken off for early pay; employerOther = employer contributions besides UIF and SDL
    public record Figures(BigDecimal gross, BigDecimal paye, BigDecimal uif, BigDecimal netPay, BigDecimal earlyPay,
                          BigDecimal employerUif, BigDecimal sdl, BigDecimal employerOther) {}

    // One change to send. payslipId is null for the employee's regular settings.
    public record Change(long employeeId, Long payslipId, Map<String, String> inputs) {}

    // SimplePay's answer to one change (problem is null when it worked)
    public record Answer(long employeeId, Long payslipId, String problem) {}

    private final SimplePayProperties props;
    private final RestClient http;

    public SimplePayClient(SimplePayProperties props) {
        this.props = props;
        // Give up after 10 seconds without a connection, or 30 seconds without an answer
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        requests.setReadTimeout(Duration.ofSeconds(30));
        this.http = RestClient.builder().baseUrl(props.baseUrl()).requestFactory(requests).build();
    }

    // The companies this key may use
    public List<Company> companies() {
        List<Company> out = new ArrayList<>();
        for (JsonNode n : get("/clients/")) {
            // Each company sits inside a "client" wrapper
            JsonNode c = n.path("client");
            out.add(new Company(c.path("id").asLong(), c.path("name").asText()));
        }
        return out;
    }

    // Everyone who works for a company
    public List<Employee> employees(long companyId) {
        // First find which pay frequencies are monthly (SimplePay calls a pay frequency a "wave")
        List<Long> monthly = new ArrayList<>();
        for (JsonNode n : get("/clients/" + companyId + "/waves?format=simplified")) {
            JsonNode w = n.path("wave");
            if (w.path("frequency").asText().equals("monthly")) monthly.add(w.path("id").asLong());
        }
        List<Employee> out = new ArrayList<>();
        for (JsonNode n : get("/clients/" + companyId + "/employees")) {
            JsonNode e = n.path("employee");
            out.add(new Employee(e.path("id").asLong(), e.path("number").asText(""), e.path("first_name").asText(""),
                    e.path("last_name").asText(""), monthly.contains(e.path("wave_id").asLong())));
        }
        return out;
    }

    // An employee's payslips, finalised or not
    public List<Slip> payslips(long employeeId) {
        List<Slip> out = new ArrayList<>();
        for (JsonNode s : get("/employees/" + employeeId + "/payslips")) {
            out.add(new Slip(s.path("id").asLong(), LocalDate.parse(s.path("date").asText()),
                    s.path("special").asBoolean(), s.path("finalised").asBoolean(), s.path("dirty").asBoolean()));
        }
        return out;
    }

    // The figures on one payslip
    public Figures figures(long payslipId) {
        JsonNode s = get("/payslips/" + payslipId);
        JsonNode off = s.path("deduction");
        BigDecimal net = amount(s.path("grand_total"), "nett_pay");
        // The employer's own contributions sit in a list of their own, under "sideline"
        JsonNode employer = null;
        for (JsonNode part : s.path("sideline")) {
            if (part.path(0).asText().equals("employer_contribution")) employer = part.path(1);
        }
        BigDecimal uif = employer == null ? Money.ZERO : amount(employer, "uif_employer");
        BigDecimal sdl = employer == null ? Money.ZERO : amount(employer, "sdl_employer");
        BigDecimal all = employer == null ? Money.ZERO : amount(employer, "total");
        return new Figures(net.add(amount(off, "total")), amount(off, "tax"), amount(off, "uif_self"), net,
                amount(off, "repayment_of_advance"), uif, sdl, all.subtract(uif).subtract(sdl));
    }

    // Enter the hours worked on Sundays and public holidays, date by date. Dates sent before are replaced.
    // Returns SimplePay's reason if it refuses, or null when it worked.
    public String sendDays(long payslipId, Map<LocalDate, String> sundays, Map<LocalDate, String> holidays) {
        // SimplePay calls them "hours" on a Sunday and "normal_hours" on a public holiday
        Map<String, Map<String, String>> days = new TreeMap<>();
        sundays.forEach((day, hours) -> days.put(day.toString(), Map.of("hours", hours)));
        holidays.forEach((day, hours) -> days.put(day.toString(), Map.of("normal_hours", hours)));
        try {
            call(() -> http.post().uri("/payslips/" + payslipId + "/calculations")
                    .header("Authorization", props.apiKey()).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("calc_type", "basic_salary", "calculation_details", Map.of("inputs_by_day", days)))
                    .retrieve().body(JsonNode.class));
            return null;
        } catch (Refused e) {
            return e.getMessage();
        }
    }

    // SimplePay understood the request but said no to what's in it
    private static class Refused extends ApiException {
        Refused(String reason) { super(HttpStatus.BAD_GATEWAY, "simplepay", reason); }
    }

    // Send a batch of changes; SimplePay answers for each one separately
    public List<Answer> send(long companyId, List<Change> changes) {
        // Put the changes in the shape SimplePay asks for
        List<Map<String, Object>> entities = new ArrayList<>();
        for (Change c : changes) {
            entities.add(c.payslipId() == null
                    ? Map.of("id", String.valueOf(c.employeeId()), "attributes", c.inputs())
                    : Map.of("id", String.valueOf(c.employeeId()), "payslip_id", String.valueOf(c.payslipId()),
                            "attributes", c.inputs()));
        }
        JsonNode body = call(() -> http.post().uri("/clients/" + companyId + "/bulk_input")
                .header("Authorization", props.apiKey()).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("entities", entities)).retrieve().body(JsonNode.class));
        List<Answer> out = new ArrayList<>();
        for (JsonNode a : body) {
            // Their documentation shows "success" as text and the real answer is true or false; this reads both
            boolean ok = a.path("success").asText().equals("true");
            out.add(new Answer(a.path("id").asLong(), a.hasNonNull("payslip_id") ? a.path("payslip_id").asLong() : null,
                    ok ? null : problem(a)));
        }
        return out;
    }

    // SimplePay's reason for refusing a change: every field's message, or the general one
    private static String problem(JsonNode answer) {
        List<String> reasons = new ArrayList<>();
        answer.path("errors").elements().forEachRemaining(e -> reasons.add(e.asText()));
        return reasons.isEmpty() ? answer.path("message").asText("SimplePay refused it") : String.join(". ", reasons);
    }

    // A payslip section is a list of pairs such as ["tax", "855.0"]; find one pair's amount (missing = 0)
    private static BigDecimal amount(JsonNode section, String name) {
        for (JsonNode pair : section) {
            if (pair.path(0).asText().equals(name)) return Money.round(new BigDecimal(pair.path(1).asText()));
        }
        return Money.ZERO;
    }

    private JsonNode get(String path) {
        return call(() -> http.get().uri(path).header("Authorization", props.apiKey())
                .accept(MediaType.APPLICATION_JSON).retrieve().body(JsonNode.class));
    }

    // Make the request, and turn anything that goes wrong into a message the employer can act on
    private JsonNode call(java.util.function.Supplier<JsonNode> request) {
        if (!props.ready()) {
            throw ApiException.unprocessable("simplepay_off", "This server has no SimplePay key");
        }
        try {
            JsonNode body = request.get();
            if (body == null) throw down("SimplePay sent an empty answer. Try again.");
            return body;
        } catch (RestClientResponseException e) {
            // Log the status only: the answer can hold names and pay
            int status = e.getStatusCode().value();
            // 400 = a field it doesn't accept, with the reason in the answer
            if (status == 400) {
                JsonNode answer = e.getResponseBodyAs(JsonNode.class);
                throw new Refused(answer == null ? "SimplePay refused it" : answer.path("message").asText("SimplePay refused it"));
            }
            log.warn("SimplePay answered {}", status);
            throw down(switch (status) {
                case 401, 403 -> "SimplePay did not accept the key. Check it in SimplePay under Manage Users.";
                case 404 -> "SimplePay can't find that company, employee or payslip, or the key may not use it.";
                case 429 -> "SimplePay's hourly limit is used up. Try again after the hour.";
                case 503 -> "SimplePay is down for maintenance. Try again in 10 minutes.";
                default -> "SimplePay could not do that (error " + status + "). Try again.";
            });
        } catch (RestClientException e) {
            // No answer at all, or one that isn't JSON
            log.warn("SimplePay could not be reached: {}", e.getClass().getSimpleName());
            throw down("SimplePay could not be reached. Try again.");
        }
    }

    // 502: the service behind us failed, not the employer's request
    private static ApiException down(String message) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "simplepay", message);
    }
}
