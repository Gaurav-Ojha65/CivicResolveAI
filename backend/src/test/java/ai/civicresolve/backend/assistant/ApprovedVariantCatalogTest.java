package ai.civicresolve.backend.assistant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovedVariantCatalogTest {
    private final ApprovedVariantCatalog catalog = new ApprovedVariantCatalog();

    @Test void approvedWordingPreservesNumbersNegationsAndSafetyCaveats() {
        assertVariant("tracking", "en", "Open Track and enter your reference and one-time tracking secret. The secret is shown only at submission and should be kept private. CivicAssist never needs it. Tracking shows status and a public timeline.",
                "only when you first submit", "never ask for it", "private tracking secret", "public timeline");
        assertVariant("confidence", "en", "Confidence is the classifier's uncalibrated category estimate. For example, 89% means the model favors one category; it is not an 89% chance that a complaint will be approved. A reviewer can correct the classification.",
                "89%", "rather than an 89% probability", "reviewer", "classification");
        assertVariant("approved_status", "en", "APPROVED means an authorized reviewer confirmed the suggested routing. It does not mean the financial complaint was resolved in the consumer's favor.",
                "authorized reviewer", "confirmed the suggested routing", "does not mean", "resolved in the consumer's favor");
        assertVariant("submit_hi", "hi", "Submit पेज खोलें और वित्तीय समस्या 20 से 5000 अक्षरों में लिखें। इस डेमो में केवल काल्पनिक जानकारी दें। रसीद पर मिला संदर्भ और गोपनीय कोड सुरक्षित रखें।",
                "20 से 5000", "केवल काल्पनिक", "गोपनीय कोड सुरक्षित रखें");
        assertVariant("tracking_hi", "hi", "Track पेज पर संदर्भ संख्या और एक बार मिला गोपनीय कोड दर्ज करें। CivicAssist आपसे कोड नहीं माँगता। वहाँ शिकायत की स्थिति और सार्वजनिक समयरेखा दिखती है।",
                "एक बार मिला गोपनीय कोड", "CivicAssist आपसे कोड नहीं मांगता", "सार्वजनिक समयरेखा");
    }

    private void assertVariant(String id, String language, String canonical, String... requiredFacts) {
        ApprovedVariantCatalog.Variant variant = catalog.find(id, canonical, language);
        assertThat(variant).as(id).isNotNull();
        assertThat(variant.version()).isEqualTo("1");
        assertThat(variant.alternative()).contains(requiredFacts);
        assertThat(catalog.find(id, canonical + " outdated", language)).isNull();
    }

    @Test void identicalVariantAndReviewerOnlyTopicNeverInvokeProvider() {
        assertThat(catalog.find("secret_hi", "संदर्भ संख्या के साथ एक बार मिला गोपनीय कोड आवश्यक है। CivicAssist को यह कोड न बताएँ। इस डेमो में खोया कोड वापस नहीं मिल सकता।", "hi")).isNull();
        assertThat(catalog.find("models", "Reviewer-only answer", "en")).isNull();
    }
}
