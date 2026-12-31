package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The seller's view of the agreements buyers accepted. An agreement is stored in the account of its acceptor, and its
 * offer and product in the account of its proposer, so the lookups here cross accounts.
 */
final class MarketplaceSubscriptions {
    /** How long AWS still takes usage of a customer whose entitlement ended. */
    static final Duration FINAL_REPORTING_WINDOW = Duration.ofHours(1);

    private final AccountAwareStorageBackend<JsonNode> agreements;
    private final AccountAwareStorageBackend<JsonNode> catalogEntities;

    MarketplaceSubscriptions(AccountAwareStorageBackend<JsonNode> agreements,
                             AccountAwareStorageBackend<JsonNode> catalogEntities) {
        this.agreements = agreements;
        this.catalogEntities = catalogEntities;
    }

    record Product(String id, String code) {}

    /** The offer with the proposal identifier and the account that owns it, the buyer's own account first. */
    Optional<AccountEntry<JsonNode>> offer(String proposalIdentifier, String buyerAccountId) {
        List<AccountEntry<JsonNode>> offers = catalogEntities.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> isOfferOf(entry.value(), proposalIdentifier))
                .toList();
        return offers.stream().filter(entry -> buyerAccountId.equals(entry.accountId())).findFirst()
                .or(() -> offers.stream().findFirst());
    }

    /** The agreement by its id, if the account is its proposer. */
    Optional<JsonNode> soldAgreement(String agreementId, String sellerAccountId) {
        return soldAgreements(sellerAccountId).stream()
                .filter(agreement -> agreementId.equals(JsonNodes.asText(agreement.path("agreementId"))))
                .findFirst();
    }

    /** The agreements the license was granted for: an agreement and the ones that replaced it share one. */
    List<JsonNode> licensedAgreements(String licenseArn, String sellerAccountId) {
        String region = AwsArnUtils.regionIfArn(licenseArn).orElse(null);
        return soldAgreements(sellerAccountId).stream()
                .filter(agreement -> licenseArn.equals(licenseArn(agreement, region)))
                .toList();
    }

    /**
     * Whether every agreement the usage record can be for has ended and its final reporting window has closed. False
     * for a customer without any agreement, as {@code ResolveCustomer} also answers for tokens no agreement has.
     */
    boolean isUnsubscribed(String licenseArn, String productCode, String customerAccountId, String sellerAccountId,
                           Instant now) {
        List<JsonNode> matching = licenseArn != null
                ? licensedAgreements(licenseArn, sellerAccountId)
                : soldAgreements(sellerAccountId).stream()
                        .filter(agreement -> acceptor(agreement).equals(customerAccountId))
                        .filter(agreement -> product(agreement)
                                .filter(product -> product.code().equals(productCode)).isPresent())
                        .toList();
        return !matching.isEmpty() && matching.stream().allMatch(agreement -> isClosed(agreement, now));
    }

    /** The product of the agreement's offer. Its code is its id when the seller's catalog doesn't hold it. */
    Optional<Product> product(JsonNode agreement) {
        String productId = JsonNodes.asText(
                agreement.path("proposalSummary").path("resources").path(0).path("id"), null);
        if (productId == null) {
            return Optional.empty();
        }
        String code = catalogEntities.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> proposer(agreement).equals(entry.accountId()))
                .map(AccountEntry::value)
                .filter(MarketplaceProducts::isProduct)
                .filter(entity -> productId.equals(JsonNodes.asText(entity.path("EntityId"))))
                .map(MarketplaceProducts::productCode)
                .findFirst().orElse(productId);
        return Optional.of(new Product(productId, code));
    }

    static String licenseArn(JsonNode agreement, String region) {
        byte[] hash = Digests.sha256(
                JsonNodes.asText(agreement.path("initialAgreementId")).getBytes(StandardCharsets.UTF_8));
        return AwsArnUtils.Arn.of("license-manager", AwsRegions.globalRegionFor(region), acceptor(agreement),
                "license:l-" + HexFormat.of().formatHex(hash).substring(0, 32)).toString();
    }

    static String acceptor(JsonNode agreement) {
        return JsonNodes.asText(agreement.path("acceptor").path("accountId"));
    }

    static String proposer(JsonNode agreement) {
        return JsonNodes.asText(agreement.path("proposer").path("accountId"));
    }

    private List<JsonNode> soldAgreements(String sellerAccountId) {
        return agreements.scanAllAccountEntries(key -> true).stream()
                .map(AccountEntry::value)
                .filter(agreement -> sellerAccountId.equals(proposer(agreement)))
                .toList();
    }

    private static boolean isClosed(JsonNode agreement, Instant now) {
        if ("REPLACED".equals(JsonNodes.asText(agreement.path("status")))) {
            return true;
        }
        Instant end = Instant.ofEpochSecond((long) JsonNodes.asDouble(agreement.path("endTime"), 0.0));
        return now.isAfter(end.plus(FINAL_REPORTING_WINDOW));
    }

    private static boolean isOfferOf(JsonNode entity, String proposalIdentifier) {
        JsonNode details = entity.path("DetailsDocument");
        return JsonNodes.asText(entity.path("EntityType")).startsWith("Offer")
                && (proposalIdentifier.equals(JsonNodes.asText(details.path("AgreementProposalId"), null))
                || proposalIdentifier.equals(JsonNodes.asText(details.path("AgreementProposalIdentifier"), null)));
    }
}
