package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MarketplaceMeteringServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<JsonNode> agreements =
            AccountAwareStorageBackend.inMemory("000000000000");
    private MarketplaceMeteringService service;

    @BeforeEach
    void setUp() {
        service = new MarketplaceMeteringService(mapper, null,
                new MarketplaceIntegrationCalls(mapper, AccountAwareStorageBackend.inMemory("000000000000")),
                AccountAwareStorageBackend.inMemory("000000000000"),
                agreements,
                AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"));
    }

    @Test
    void registerUsageReturnsPs256Jwt() throws Exception {
        String jwt = service.handle("RegisterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"PublicKeyVersion\":1}"), "us-east-1")
                .path("Signature").asString();
        String header = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]), StandardCharsets.UTF_8);
        assertEquals("PS256", mapper.readTree(header).path("alg").asString());
        assertEquals(256, Base64.getUrlDecoder().decode(jwt.split("\\.")[2]).length);
    }

    @Test
    void usageAfterTheFinalReportingWindowIsNotSubscribed() throws Exception {
        long now = System.currentTimeMillis() / 1000L;
        putAgreement("agr-open", "agr-open", "222222222222", "CANCELLED", now - 1800);
        putAgreement("agr-closed", "agr-closed", "333333333333", "CANCELLED", now - 7200);

        assertEquals("Success", meter("222222222222", null).path("Status").asString());
        assertEquals("Success", meter("999999999999", null).path("Status").asString());
        JsonNode closed = meter("333333333333", null);
        assertEquals("CustomerNotSubscribed", closed.path("Status").asString());
        assertFalse(closed.has("MeteringRecordId"));
        assertEquals("CustomerNotSubscribed", meter("333333333333", licenseOf("agr-closed")).path("Status").asString());
    }

    @Test
    void aReplacedAgreementIsMeteredThroughTheLicenseItShares() throws Exception {
        long now = System.currentTimeMillis() / 1000L;
        putAgreement("agr-old", "agr-old", "222222222222", "REPLACED", now + 86400);
        putAgreement("agr-new", "agr-old", "222222222222", "ACTIVE", now + 86400);

        assertEquals(licenseOf("agr-old"), licenseOf("agr-new"));
        assertEquals("Success", meter("222222222222", licenseOf("agr-old")).path("Status").asString());
    }

    private String licenseOf(String agreementId) throws Exception {
        return service.handle("ResolveCustomer", mapper.readTree("{\"RegistrationToken\":\"" + agreementId + "\"}"),
                "us-east-1").path("LicenseArn").asString();
    }

    private JsonNode meter(String customer, String licenseArn) throws Exception {
        String identity = licenseArn == null ? "" : ",\"LicenseArn\":\"" + licenseArn + "\"";
        return service.handle("BatchMeterUsage", mapper.readTree("{" + (licenseArn == null
                ? "\"ProductCode\":\"prod-1\"," : "") + "\"UsageRecords\":[{\"Timestamp\":"
                + System.currentTimeMillis() / 1000L + ",\"Dimension\":\"users\",\"Quantity\":1,"
                + "\"CustomerAWSAccountId\":\"" + customer + "\"" + identity + "}]}"), "us-east-1")
                .path("Results").path(0);
    }

    private void putAgreement(String id, String initialId, String acceptor, String status, long endTime)
            throws Exception {
        agreements.put(id, mapper.readTree("""
                {"agreementId":"%s","initialAgreementId":"%s","status":"%s","endTime":%d,
                "acceptor":{"accountId":"%s"},"proposer":{"accountId":"000000000000"},
                "proposalSummary":{"offerId":"offer-1","resources":[{"id":"prod-1","type":"SaaSProduct"}]}}
                """.formatted(id, initialId, status, endTime, acceptor)));
    }

    @Test
    void meteringStateIsRegionScoped() throws Exception {
        long timestamp = System.currentTimeMillis() / 1000L;
        JsonNode request = mapper.readTree("{\"ProductCode\":\"prod-local\",\"Timestamp\":" + timestamp
                + ",\"UsageDimension\":\"requests\",\"UsageQuantity\":1}");
        String east = service.handle("MeterUsage", request, "us-east-1").path("MeteringRecordId").asString();
        String west = service.handle("MeterUsage", request, "us-west-2").path("MeteringRecordId").asString();
        assertNotEquals(east, west);
    }


    @Test
    void genericValidationUsesValidationException() throws Exception {
        long timestamp = System.currentTimeMillis() / 1000L;

        AwsException quantity = assertThrows(AwsException.class, () -> service.handle("MeterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"Timestamp\":" + timestamp
                        + ",\"UsageDimension\":\"requests\",\"UsageQuantity\":1.5}"), "us-east-1"));
        assertEquals("ValidationException", quantity.getErrorCode());

        AwsException records = assertThrows(AwsException.class, () -> service.handle("BatchMeterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"UsageRecords\":\"not-an-array\"}"), "us-east-1"));
        assertEquals("ValidationException", records.getErrorCode());

        AwsException clientToken = assertThrows(AwsException.class, () -> service.handle("MeterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"Timestamp\":" + timestamp
                        + ",\"UsageDimension\":\"requests\",\"UsageQuantity\":1,\"ClientToken\":\""
                        + "x".repeat(65) + "\"}"), "us-east-1"));
        assertEquals("ValidationException", clientToken.getErrorCode());

        AwsException nonce = assertThrows(AwsException.class, () -> service.handle("RegisterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"PublicKeyVersion\":1,\"Nonce\":\""
                        + "x".repeat(256) + "\"}"), "us-east-1"));
        assertEquals("ValidationException", nonce.getErrorCode());
    }

    @Test
    void fractionalQuantityAndBlankProductCodeAreRejected() throws Exception {
        long timestamp = System.currentTimeMillis() / 1000L;
        assertThrows(AwsException.class, () -> service.handle("MeterUsage", mapper.readTree(
                "{\"ProductCode\":\"prod-local\",\"Timestamp\":" + timestamp
                        + ",\"UsageDimension\":\"requests\",\"UsageQuantity\":1.5}"), "us-east-1"));
        assertThrows(AwsException.class, () -> service.handle("RegisterUsage", mapper.readTree(
                "{\"ProductCode\":\"\",\"PublicKeyVersion\":1}"), "us-east-1"));
    }
}
