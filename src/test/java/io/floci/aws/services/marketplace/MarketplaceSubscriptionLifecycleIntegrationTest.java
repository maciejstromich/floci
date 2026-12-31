package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A buyer account subscribes to the product of a seller account and cancels, as the seller sees it. */
@QuarkusTest
class MarketplaceSubscriptionLifecycleIntegrationTest {
    private static final String SELLER = "111122223333";
    private static final String BUYER = "444455556666";
    private static final String AGREEMENT = "AWSMPCommerceService_v20200301.";
    private static final String METERING = "AWSMPMeteringService.";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @TestHTTPResource
    URI endpoint;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theSellerGetsTheEventsOfASubscriptionAndResolvesItsCustomer() throws Exception {
        String productId = createEntity("CreateProduct", "SaaSProduct@1.0", "{\"Description\":{\"ProductCode\":\"code-lifecycle\"}}");
        String offerId = createEntity("CreateOffer", "Offer@1.0", "{\"AgreementProposalId\":\"ap-Lifecycle1\",\"ProductId\":\""
                + productId + "\"}");
        try (EventBridgeClient events = AwsTestClients.create(
                EventBridgeClient.builder(), SELLER, Region.US_EAST_1, endpoint);
                SqsClient sqs = AwsTestClients.create(SqsClient.builder(), SELLER, Region.US_EAST_1, endpoint)) {
            String queue = sqs.createQueue(r -> r.queueName("marketplace-lifecycle")).queueUrl();
            String queueArn = sqs.getQueueAttributes(r -> r.queueUrl(queue).attributeNames(QueueAttributeName.QUEUE_ARN))
                    .attributes().get(QueueAttributeName.QUEUE_ARN);
            events.putRule(r -> r.name("marketplace").eventPattern("{\"source\":[\"aws.agreement-marketplace\"]}"));
            events.putTargets(r -> r.rule("marketplace").targets(t -> t.id("queue").arn(queueArn)));

            String requestId = rpc(BUYER, AGREEMENT + "CreateAgreementRequest", """
                    {"intent":"NEW","agreementProposalIdentifier":"ap-Lifecycle1","requestedTerms":[{"id":"term-1"}]}
                    """).path("agreementRequestId").asString();
            String agreementId = rpc(BUYER, AGREEMENT + "AcceptAgreementRequest",
                    "{\"agreementRequestId\":\"" + requestId + "\"}").path("agreementId").asString();

            JsonNode customer = rpc(SELLER, METERING + "ResolveCustomer",
                    "{\"RegistrationToken\":\"" + agreementId + "\"}");
            assertEquals("code-lifecycle", customer.path("ProductCode").asString());
            assertEquals(BUYER, customer.path("CustomerAWSAccountId").asString());
            assertEquals(agreementId, customer.path("Metadata").path("AgreementId").asString());
            assertEquals(SELLER, rpc(SELLER, AGREEMENT + "DescribeAgreement",
                    "{\"agreementId\":\"" + agreementId + "\"}").path("proposer").path("accountId").asString());

            Map<String, JsonNode> subscribed = receive(sqs, queue, 2);
            assertEquals(Set.of("Purchase Agreement Created - Proposer", "License Updated - Manufacturer"),
                    subscribed.keySet());
            JsonNode created = subscribed.get("Purchase Agreement Created - Proposer");
            assertEquals(SELLER, created.path("account").asString());
            assertEquals("arn:aws:aws-marketplace::aws:agreement:" + agreementId,
                    created.path("resources").path(0).asString());
            assertEquals("NEW", created.path("detail").path("agreement").path("intent").asString());
            assertEquals("ACTIVE", created.path("detail").path("agreement").path("status").asString());
            assertTrue(Instant.parse(created.path("detail").path("agreement").path("endTime").asString())
                    .isAfter(Instant.now()));
            assertEquals(offerId, created.path("detail").path("offer").path("id").asString());
            JsonNode license = subscribed.get("License Updated - Manufacturer").path("detail");
            assertEquals(customer.path("LicenseArn"), license.path("license").path("arn"));
            assertEquals("code-lifecycle", license.path("product").path("code").asString());
            assertEquals(productId, license.path("product").path("id").asString());
            assertEquals(BUYER, license.path("acceptor").path("accountId").asString());

            rpc(BUYER, AGREEMENT + "CancelAgreement", "{\"agreementId\":\"" + agreementId + "\"}");
            rpc(BUYER, AGREEMENT + "CancelAgreement", "{\"agreementId\":\"" + agreementId + "\"}");

            Map<String, JsonNode> ended = receive(sqs, queue, 2);
            assertEquals(Set.of("Purchase Agreement Ended - Proposer", "License Deprovisioned - Manufacturer"),
                    ended.keySet());
            assertEquals("CANCELLED", ended.get("Purchase Agreement Ended - Proposer").path("detail")
                    .path("agreement").path("status").asString());
            assertTrue(sqs.receiveMessage(r -> r.queueUrl(queue)).messages().isEmpty());

            JsonNode usage = rpc(SELLER, METERING + "BatchMeterUsage", "{\"UsageRecords\":[{\"Timestamp\":"
                    + Instant.now().getEpochSecond() + ",\"Dimension\":\"users\",\"Quantity\":1,"
                    + "\"CustomerAWSAccountId\":\"" + BUYER + "\",\"LicenseArn\":"
                    + customer.path("LicenseArn") + "}]}").path("Results").path(0);
            assertEquals("Success", usage.path("Status").asString(), "the final reporting window is open");
            assertFalse(usage.path("MeteringRecordId").asString().isEmpty());
        }
    }

    private Map<String, JsonNode> receive(SqsClient sqs, String queue, int count) {
        Map<String, JsonNode> received = new HashMap<>();
        Instant deadline = Instant.now().plusSeconds(20);
        while (received.size() < count && Instant.now().isBefore(deadline)) {
            List<Message> messages = sqs.receiveMessage(
                    r -> r.queueUrl(queue).waitTimeSeconds(2).maxNumberOfMessages(10)).messages();
            for (Message message : messages) {
                JsonNode event = mapper.readTree(message.body());
                received.put(event.path("detail-type").asString(), event);
                sqs.deleteMessage(r -> r.queueUrl(queue).receiptHandle(message.receiptHandle()));
            }
        }
        return received;
    }

    private String createEntity(String changeType, String type, String details) {
        String changeSetId = mapper.readTree(catalog("/StartChangeSet", "{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":"
                + "[{\"ChangeType\":\"" + changeType + "\",\"Entity\":{\"Type\":\""
                + type + "\"},\"DetailsDocument\":" + details + "}]}")).path("ChangeSetId").asString();
        JsonNode changeSet = mapper.readTree(given()
                .header("Authorization", auth(SELLER))
                .get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + changeSetId)
                .then().statusCode(200).extract().asString());
        String identifier = changeSet.path("ChangeSet").path(0).path("Entity").path("Identifier").asString();
        return identifier.contains("@") ? identifier.substring(0, identifier.indexOf('@')) : identifier;
    }

    private static String catalog(String path, String body) {
        return given().contentType("application/json").header("Authorization", auth(SELLER)).body(body)
                .post(path).then().statusCode(200).extract().asString();
    }

    private JsonNode rpc(String account, String target, String body) {
        return mapper.readTree(given()
                .contentType(target.startsWith(METERING) ? "application/x-amz-json-1.1" : "application/x-amz-json-1.0")
                .header("Authorization", auth(account))
                .header("X-Amz-Target", target)
                .body(body)
                .post("/")
                .then().statusCode(200).extract().asString());
    }

    private static String auth(String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260908/us-east-1/aws-marketplace/aws4_request";
    }
}
