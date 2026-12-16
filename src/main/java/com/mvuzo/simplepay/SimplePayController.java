package com.mvuzo.simplepay;

import com.mvuzo.auth.AuthFilter;
import com.mvuzo.common.Times;
import com.mvuzo.simplepay.SimplePayClient.Company;
import com.mvuzo.simplepay.SimplePayService.Choice;
import com.mvuzo.simplepay.SimplePayService.Match;
import com.mvuzo.simplepay.SimplePayService.Row;
import com.mvuzo.simplepay.SimplePayService.Status;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The employer dashboard's SimplePay parts: connecting on the Settings tab, sending on the Payroll tab. */
@RestController
@RequestMapping("/api/employer/simplepay")
public class SimplePayController {

    // Which SimplePay company to connect
    public record Connect(@NotNull Long companyId) {}

    // Which SimplePay employee each worker is
    public record Matches(@NotNull Map<UUID, Long> workers) {}

    private final SimplePayService simplePay;

    public SimplePayController(SimplePayService simplePay) {
        this.simplePay = simplePay;
    }

    // Is SimplePay connected, and who is matched?
    @GetMapping
    Status status(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return simplePay.status(employerId);
    }

    // The companies to choose from
    @GetMapping("/companies")
    List<Company> companies(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return simplePay.companies(employerId);
    }

    @PostMapping
    Status connect(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @Valid @RequestBody Connect body) {
        return simplePay.connect(employerId, body.companyId());
    }

    @DeleteMapping
    Status disconnect(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return simplePay.disconnect(employerId);
    }

    // SimplePay's employees, to match workers with
    @GetMapping("/employees")
    List<Choice> employees(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId) {
        return simplePay.employees(employerId);
    }

    @PostMapping("/workers")
    List<Match> match(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @Valid @RequestBody Matches body) {
        return simplePay.match(employerId, body.workers());
    }

    // One month: our figures next to SimplePay's
    @GetMapping("/payroll/{period}")
    List<Row> month(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return simplePay.month(employerId, Times.parsePeriod(period));
    }

    // Send the locked month
    @PostMapping("/payroll/{period}/send")
    List<Row> send(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return simplePay.send(employerId, Times.parsePeriod(period));
    }

    // Fetch SimplePay's figures
    @PostMapping("/payroll/{period}/read")
    List<Row> read(@RequestAttribute(AuthFilter.EMPLOYER_ID) UUID employerId, @PathVariable String period) {
        return simplePay.read(employerId, Times.parsePeriod(period));
    }
}
