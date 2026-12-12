package com.mvuzo.payout;

import com.mvuzo.common.ApiException;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Everyday essentials a worker can buy from earned wages with no fee. The vendor here is a stand-in:
 * the codes it returns are random and work nowhere.
 */
@Component
public class Essentials {

    public record Product(String type, String label, String recipientLabel, String recipientPattern,
                          List<String> networks, BigDecimal min, BigDecimal max) {}

    public record Issued(String label, String recipient, String code) {}

    public static final List<String> NETWORKS = List.of("MTN", "Vodacom", "Cell C", "Telkom");

    public static final Map<String, Product> CATALOGUE = Map.of(
            "AIRTIME", new Product("AIRTIME", "Airtime", "Cellphone number", "0[6-8]\\d{8}", NETWORKS,
                    new BigDecimal("5"), new BigDecimal("500")),
            "DATA", new Product("DATA", "Data", "Cellphone number", "0[6-8]\\d{8}", NETWORKS,
                    new BigDecimal("10"), new BigDecimal("500")),
            "ELECTRICITY", new Product("ELECTRICITY", "Prepaid electricity", "Meter number", "\\d{11}|\\d{13}", List.of(),
                    new BigDecimal("20"), new BigDecimal("2000")),
            "GROCERY", new Product("GROCERY", "Grocery voucher", null, null, List.of(),
                    new BigDecimal("50"), new BigDecimal("1000")));

    private final SecureRandom random = new SecureRandom();

    public Product product(String type) {
        Product p = type == null ? null : CATALOGUE.get(type.toUpperCase());
        if (p == null) throw ApiException.badRequest("unknown_product", "Choose airtime, data, electricity or a grocery voucher");
        return p;
    }

    /** Checks the request and returns the label to store, for example "Airtime · MTN". */
    public String validate(Product p, String network, String recipient, BigDecimal amount) {
        if (amount.compareTo(p.min()) < 0 || amount.compareTo(p.max()) > 0) {
            throw ApiException.unprocessable("amount_out_of_range",
                    p.label() + " must be between R" + p.min() + " and R" + p.max());
        }
        if (p.recipientPattern() != null && (recipient == null || !recipient.replace(" ", "").matches(p.recipientPattern()))) {
            throw ApiException.badRequest("invalid_recipient", "Enter a valid " + p.recipientLabel().toLowerCase());
        }
        if (!p.networks().isEmpty()) {
            if (network == null || !p.networks().contains(network)) {
                throw ApiException.badRequest("invalid_network", "Choose MTN, Vodacom, Cell C or Telkom");
            }
            return p.label() + " · " + network;
        }
        return p.label();
    }

    /** Stand-in vendor: returns a voucher PIN, or a 20-digit token for electricity. */
    public String issue(Product p) {
        int digits = p.type().equals("ELECTRICITY") ? 20 : 16;
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < digits; i++) {
            if (i > 0 && i % 4 == 0) code.append(' ');
            code.append(random.nextInt(10));
        }
        return code.toString();
    }
}
