package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.marketplace.MarketplaceSubscriptions.Product;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;

/**
 * Sends the agreement and license events of the AWS Marketplace seller guide to the default bus of the proposer.
 *
 * <p>The proposer of a Floci agreement owns the product too, and AWS sends a seller that is both the proposer and the
 * manufacturer only the {@code - Proposer} form of an agreement event. License events have a {@code - Manufacturer}
 * form only.
 *
 * @see <a href="https://docs.aws.amazon.com/marketplace/latest/userguide/notifications-eventbridge.html">Amazon
 *      EventBridge events</a>
 */
@ApplicationScoped
class MarketplaceEventPublisher {
    private static final String SOURCE = "aws.agreement-marketplace";
    private static final String CATALOG = "AWSMarketplace";
    private static final String MARKETPLACE_ACCOUNT = "aws"; // partition-literal: the account of agreement ARNs

    private final EventBridgeService eventBridge;
    private final ObjectMapper mapper;

    @Inject
    MarketplaceEventPublisher(EventBridgeService eventBridge, ObjectMapper mapper) {
        this.eventBridge = eventBridge;
        this.mapper = mapper;
    }

    /** An accepted agreement request: {@code product} is null when the request names no offer of the catalog. */
    void agreementAccepted(JsonNode agreement, String intent, Product product, String region) {
        ObjectNode detail = detail(agreement);
        ObjectNode accepted = (ObjectNode) detail.path("agreement");
        accepted.put("intent", intent).put("status", JsonNodes.asText(agreement.path("status")));
        for (String field : new String[] {"acceptanceTime", "startTime", "endTime"}) {
            accepted.put(field, timestamp(agreement.path(field)));
        }
        String change = "AMEND".equals(intent) ? "Amended" : "Created";
        publish("Purchase Agreement " + change + " - Proposer", detail, agreement, region);
        publishLicense("License Updated - Manufacturer", agreement, product, region);
    }

    void agreementEnded(JsonNode agreement, Product product, String region) {
        ObjectNode detail = detail(agreement);
        ((ObjectNode) detail.path("agreement")).put("status", JsonNodes.asText(agreement.path("status")));
        publish("Purchase Agreement Ended - Proposer", detail, agreement, region);
        publishLicense("License Deprovisioned - Manufacturer", agreement, product, region);
    }

    private void publishLicense(String detailType, JsonNode agreement, Product product, String region) {
        if (product == null) {
            return;
        }
        ObjectNode detail = detail(agreement);
        detail.putObject("product").put("code", product.code()).put("id", product.id());
        detail.putObject("license").put("arn", MarketplaceSubscriptions.licenseArn(agreement, region));
        publish(detailType, detail, agreement, region);
    }

    private ObjectNode detail(JsonNode agreement) {
        ObjectNode detail = mapper.createObjectNode()
                .put("requestId", UUID.randomUUID().toString())
                .put("catalog", CATALOG);
        detail.putObject("agreement").put("id", JsonNodes.asText(agreement.path("agreementId")));
        detail.putObject("acceptor").put("accountId", MarketplaceSubscriptions.acceptor(agreement));
        detail.putObject("proposer").put("accountId", MarketplaceSubscriptions.proposer(agreement));
        JsonNode offerId = agreement.path("proposalSummary").path("offerId");
        if (offerId.isString()) {
            detail.putObject("offer").put("id", JsonNodes.asText(offerId));
        }
        return detail;
    }

    private void publish(String detailType, ObjectNode detail, JsonNode agreement, String region) {
        String arn = AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "aws-marketplace", MARKETPLACE_ACCOUNT,
                "agreement:" + JsonNodes.asText(agreement.path("agreementId"))).toString();
        RequestScopes.runAs(MarketplaceSubscriptions.proposer(agreement), region,
                () -> eventBridge.publishServiceEvent(SOURCE, detailType, detail.toString(), arn, region));
    }

    private static String timestamp(JsonNode epochSeconds) {
        return Instant.ofEpochSecond((long) JsonNodes.asDouble(epochSeconds, 0.0)).toString();
    }
}
