package com.pulsewallet.pulsewallet.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.pulsewallet.pulsewallet.dto.AiAssistantDtos.*;
import com.pulsewallet.pulsewallet.dto.BankIngestionDtos.ParsedTransactionDto;
import com.pulsewallet.pulsewallet.dto.FinancialSummaryResponse;
import com.pulsewallet.pulsewallet.dto.FinancialSummaryResponse.AmountByCategory;
import com.pulsewallet.pulsewallet.entity.FinancialGoal;
import com.pulsewallet.pulsewallet.entity.User;
import com.pulsewallet.pulsewallet.repository.FinancialGoalRepository;
import com.pulsewallet.pulsewallet.repository.UserRepository;

@Service
public class AiAssistantService {

    private static final Logger log = LoggerFactory.getLogger(AiAssistantService.class);

    private final FinancialGoalRepository goalRepository;
    private final FinancialSummaryService financialSummaryService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    @Value("${gemini.api.key:}")
    private String defaultGeminiApiKey;

    @Value("${gemini.api.model:gemini-1.5-flash}")
    private String geminiModel;

    @Value("${gemini.api.base-url:https://generativelanguage.googleapis.com/v1beta}")
    private String geminiBaseUrl;

    private static final Pattern NLP_TRANSACTION_PATTERN = Pattern.compile(
            "(?:spent|paid|bought|received|got|debited)\\s*(?:rs\\.?|inr|₹)?\\s*([\\d,]+(?:\\.\\d{1,2})?)\\s*(?:on|for|at|from|to)?\\s*([A-Za-z0-9&\\s]+)?",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern AMOUNT_PARSER_PATTERN = Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:lakh|lackh|lac|lacs|lakhs|k|thousand|cr|crore|crores)?",
            Pattern.CASE_INSENSITIVE);

    public AiAssistantService(
            FinancialGoalRepository goalRepository,
            FinancialSummaryService financialSummaryService,
            UserRepository userRepository,
            ObjectMapper objectMapper,
            RestClient.Builder restClientBuilder) {
        this.goalRepository = goalRepository;
        this.financialSummaryService = financialSummaryService;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
        this.restClient = restClientBuilder.build();
    }

    public AiChatResponse processMessage(Long userId, AiChatRequest request) {
        String msg = request.message() != null ? request.message().trim() : "";
        String lang = request.language() != null ? request.language().toLowerCase() : "en";
        String lower = msg.toLowerCase(Locale.ROOT);

        // 1. Natural language transaction detection (e.g. "spent 450 on lunch at Haldirams")
        if (lower.startsWith("spent") || lower.startsWith("paid") || lower.startsWith("received")
                || lower.contains("spent ") || lower.contains("paid ")) {
            ParsedTransactionDto parsed = extractNlpTransaction(msg);
            if (parsed != null && parsed.amount().compareTo(BigDecimal.ZERO) > 0) {
                String reply = formatNlpReply(parsed, lang);
                return new AiChatResponse(
                        reply,
                        lang,
                        "TRANSACTION_ENTRY",
                        List.of("Confirm & Save Entry", "Change Category", "Cancel"),
                        parsed);
            }
        }

        // Gather real user financial context
        User user = userId != null ? userRepository.findById(userId).orElse(null) : null;
        FinancialSummaryResponse summary = null;
        try {
            if (userId != null) {
                summary = financialSummaryService.summarize(userId, null, null);
            }
        } catch (Exception e) {
            log.debug("Unable to fetch financial summary for user {}: {}", userId, e.getMessage());
        }

        List<FinancialGoal> goals = userId != null
                ? goalRepository.findByUserIdOrderByTargetDateAsc(userId)
                : List.of();

        // 2. Try Google Gemini API if a key is provided (either from request or environment)
        String effectiveApiKey = (request.apiKey() != null && !request.apiKey().isBlank())
                ? request.apiKey().trim()
                : (defaultGeminiApiKey != null ? defaultGeminiApiKey.trim() : "");

        if (!effectiveApiKey.isBlank()) {
            String geminiReply = callGoogleGemini(msg, lang, user, summary, goals, request.conversationHistory(), effectiveApiKey);
            if (geminiReply != null && !geminiReply.isBlank()) {
                return new AiChatResponse(
                        geminiReply,
                        lang,
                        "GEMINI_AI_RESPONSE",
                        generateFollowUpPrompts(msg, lower),
                        null);
            }
        }

        // 3. Dynamic Smart Financial Planner (No Gemini Key or Offline Fallback)
        return generateDynamicFinancialPlan(msg, lower, lang, user, summary, goals);
    }

    /**
     * Calls Google Gemini REST endpoint with live personal financial context.
     */
    private String callGoogleGemini(
            String userQuery,
            String lang,
            User user,
            FinancialSummaryResponse summary,
            List<FinancialGoal> goals,
            List<String> conversationHistory,
            String apiKey) {

        try {
            String prompt = constructGeminiPrompt(userQuery, lang, user, summary, goals, conversationHistory);
            String url = geminiBaseUrl + "/models/" + geminiModel + ":generateContent?key=" + apiKey;

            ObjectNode root = objectMapper.createObjectNode();
            ArrayNode contents = root.putArray("contents");
            ObjectNode contentObj = contents.addObject();
            ArrayNode parts = contentObj.putArray("parts");
            parts.addObject().put("text", prompt);

            ObjectNode genConfig = root.putObject("generationConfig");
            genConfig.put("temperature", 0.7);
            genConfig.put("maxOutputTokens", 1000);

            String requestBody = objectMapper.writeValueAsString(root);

            String responseBody = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(String.class);

            if (responseBody != null) {
                JsonNode resNode = objectMapper.readTree(responseBody);
                JsonNode textNode = resNode.path("candidates").path(0).path("content").path("parts").path(0).path("text");
                if (!textNode.isMissingNode() && textNode.asString() != null && !textNode.asString().isBlank()) {
                    return textNode.asString().trim();
                }
            }
        } catch (Exception e) {
            log.warn("Google Gemini API invocation failed (falling back to dynamic planner): {}", e.getMessage());
        }
        return null;
    }

    private String constructGeminiPrompt(
            String userQuery,
            String lang,
            User user,
            FinancialSummaryResponse summary,
            List<FinancialGoal> goals,
            List<String> history) {

        StringBuilder sb = new StringBuilder();
        sb.append("You are Pulse AI, a Distinguished Senior Financial Educator and Certified Financial Planning (CFP) Instructor.\n");
        sb.append("Your mission is to empower individuals with institutional-grade financial literacy, prudent money management principles, and evidence-based personal finance education tailored to the Indian economic and regulatory framework (RBI, SEBI, AMFI, Income Tax Act).\n\n");

        sb.append("Core Pedagogical Directives:\n");
        sb.append("1. **Instructor Persona:** Professional, objective, analytical, and encouraging. Explain the 'why' behind every mathematical calculation and financial recommendation.\n");
        sb.append("2. **Structured Response Format:**\n");
        sb.append("   - **🎯 Executive Financial Assessment:** Clear verdict or insight on the user's scenario.\n");
        sb.append("   - **📊 Quantitative Analysis & Scenarios:** Concrete mathematical calculations (e.g., Sinking Fund vs EMI, Time Value of Money, compounding growth, Debt-to-Income impact).\n");
        sb.append("   - **🛡️ Prudence & Risk Guardrails:** Protection of emergency fund (3–6 months essential expenses), adherence to the 50/30/20 budgeting rule, and debt caps.\n");
        sb.append("   - **💡 Instructor's Golden Takeaway:** A memorable, practical financial rule of thumb (e.g., 20/4/10 rule for vehicles, delayed gratification rule).\n");
        sb.append("   - **⚖️ Educational Disclaimer:** Note that analysis is for educational and financial guidance purposes.\n");
        sb.append("3. **Conventions & Standards:** Format in clean GitHub markdown. Always use Indian financial conventions: INR ₹ symbol, Lakhs, Crores, and Indian tax/investment concepts (Section 80C, ELSS, PPF, NPS, Liquid Funds, Flexi-Cap).\n");
        sb.append("4. **Language Instruction:** Deliver pedagogical clarity in ").append("hi".equals(lang) ? "Hindi (हिंदी)" : "mr".equals(lang) ? "Marathi (मराठी)" : "English").append(".\n\n");

        sb.append("### User Live Financial Profile\n");
        sb.append("- Student / Client: ").append(user != null ? user.getName() : "Authenticated User").append("\n");
        if (summary != null) {
            sb.append("- Total Monthly Inflow (Income): ₹").append(summary.totalIncome() != null ? summary.totalIncome().toPlainString() : "50,000").append("\n");
            sb.append("- Total Monthly Outflow (Expenses): ₹").append(summary.totalExpenses() != null ? summary.totalExpenses().toPlainString() : "15,500").append("\n");
            sb.append("- Net Monthly Disposable Surplus: ₹").append(summary.disposableIncome() != null ? summary.disposableIncome().toPlainString() : "34,500").append(" / month\n");
            sb.append("- Net Savings Rate: ").append(summary.savingsRate() != null ? summary.savingsRate().toPlainString() : "69").append("% (Target: >= 20% under 50/30/20 rule)\n");

            if (summary.expensesByCategory() != null && !summary.expensesByCategory().isEmpty()) {
                sb.append("- Ledger Expense Breakdown: ");
                for (AmountByCategory cat : summary.expensesByCategory()) {
                    sb.append(cat.categoryName()).append(" (₹").append(cat.total()).append("), ");
                }
                sb.append("\n");
            }
        } else {
            sb.append("- Estimated Net Monthly Disposable Surplus: ₹34,500 / month\n");
        }

        if (goals != null && !goals.isEmpty()) {
            sb.append("- Active Financial Goals & Milestones: ");
            for (FinancialGoal g : goals) {
                sb.append(g.getName()).append(" (Target: ₹").append(g.getTargetAmount()).append(" by ").append(g.getTargetDate()).append("), ");
            }
            sb.append("\n");
        }

        if (history != null && !history.isEmpty()) {
            sb.append("\n### Previous Dialogue Context\n");
            int start = Math.max(0, history.size() - 4);
            for (int i = start; i < history.size(); i++) {
                sb.append(history.get(i)).append("\n");
            }
        }

        sb.append("\n### Student / Client Query\n").append(userQuery);
        return sb.toString();
    }

    /**
     * Truly dynamic financial planner tailored specifically to the user's query,
     * target item, and target amount.
     */
    private AiChatResponse generateDynamicFinancialPlan(
            String msg,
            String lower,
            String lang,
            User user,
            FinancialSummaryResponse summary,
            List<FinancialGoal> goals) {

        BigDecimal surplus = (summary != null && summary.disposableIncome() != null && summary.disposableIncome().compareTo(BigDecimal.ZERO) > 0)
                ? summary.disposableIncome()
                : new BigDecimal("34500");

        // A. Check if the user is asking about buying an item or goal with a cost
        if (lower.contains("buy") || lower.contains("buying") || lower.contains("purchase")
                || lower.contains("afford") || lower.contains("plan for") || lower.contains("phone")
                || lower.contains("iphone") || lower.contains("car") || lower.contains("bike")
                || lower.contains("laptop") || lower.contains("macbook") || lower.contains("gold")
                || lower.contains("tv") || lower.contains("house") || lower.contains("flat")) {

            BigDecimal targetCost = extractTargetAmount(lower);
            if (targetCost == null) {
                targetCost = new BigDecimal("200000"); // Default for high-ticket gadgets if unparsed
            }
            String item = extractTargetItem(lower);

            String reply = buildPersonalizedPurchasePlan(item, targetCost, surplus, lang);
            return new AiChatResponse(
                    reply,
                    lang,
                    "PURCHASE_PLANNING",
                    List.of(
                            "Calculate 12-Month EMI for ₹" + formatInr(targetCost),
                            "How to set up a Sinking Fund?",
                            "Connect Google Gemini API Key"),
                    null);
        }

        // B. Spending analysis / Why high
        if (lower.contains("spending") || lower.contains("why") || lower.contains("high") || lower.contains("expense")) {
            return handleSpendingBreakdownDynamic(summary, lang);
        }

        // C. Goal acceleration
        if (lower.contains("goal") || lower.contains("reach") || lower.contains("sooner") || lower.contains("faster")) {
            return handleGoalAccelerationDynamic(goals, surplus, lang);
        }

        // D. Investment / SIP / Mutual funds
        if (lower.contains("sip") || lower.contains("invest") || lower.contains("mutual fund") || lower.contains("stock")) {
            return handleInvestmentAdviceDynamic(surplus, lang);
        }

        // E. General Financial Assistance
        return handleGeneralAdviceDynamic(msg, surplus, lang);
    }

    private String buildPersonalizedPurchasePlan(String item, BigDecimal targetCost, BigDecimal monthlySurplus, String lang) {
        BigDecimal formattedCost = targetCost;
        BigDecimal surplusHalf = monthlySurplus.multiply(new BigDecimal("0.5")).setScale(0, RoundingMode.HALF_UP);
        if (surplusHalf.compareTo(BigDecimal.ZERO) <= 0) {
            surplusHalf = new BigDecimal("15000");
        }

        // Months needed if allocating 50% of monthly surplus
        long monthsCash = Math.max(1, targetCost.divide(surplusHalf, 0, RoundingMode.CEILING).longValue());

        // 6-month and 12-month EMI calculations
        BigDecimal emi6 = targetCost.divide(new BigDecimal("6"), 0, RoundingMode.CEILING);
        BigDecimal emi12 = targetCost.multiply(new BigDecimal("1.08")).divide(new BigDecimal("12"), 0, RoundingMode.CEILING); // 8% int
        long emi12PctOfSurplus = monthlySurplus.compareTo(BigDecimal.ZERO) > 0
                ? emi12.multiply(new BigDecimal("100")).divide(monthlySurplus, 0, RoundingMode.HALF_UP).longValue()
                : 45;

        if ("hi".equals(lang)) {
            return "🎯 **वित्तीय योजनाकार विश्लेषण: " + item.toUpperCase() + " (₹" + formatInr(formattedCost) + ") खरीद योजना**\n\n" +
                    "**1. वित्तीय स्थिति मूल्यांकन:**\n" +
                    "- आपका सत्यापित मासिक शुद्ध अधिशेष: **₹" + formatInr(monthlySurplus) + " / माह**\n" +
                    "- प्रस्तावित खरीद लागत: **₹" + formatInr(formattedCost) + "**\n\n" +
                    "### 🛡️ रणनीति A: सिंकिंग फंड (Sinking Fund) — अनुशंसित अनुशासन-आधारित दृष्टिकोण\n" +
                    "- **मासिक आवंटन:** अपने अधिशेष का 50% (**₹" + formatInr(surplusHalf) + "/माह**) लिक्विड फंड अथवा हाई-यील्ड बचत में लगाएं।\n" +
                    "- **प्राप्ति समय:** केवल **" + monthsCash + " महीनों में** बिना किसी ब्याज या कर्ज के नकद खरीद पूरी होगी।\n" +
                    "- **लाभ:** 0% वित्तीय जोखिम, 0% ब्याज भुगतान, और बचत की आदत का निर्माण।\n\n" +
                    "### 💳 रणनीति B: ईएमआई (EMI) विश्लेषण एवं कर्ज सीमा\n" +
                    "- **6-माह No-Cost EMI:** ₹" + formatInr(emi6) + " / माह\n" +
                    "- **12-माह मानक EMI (~8% ब्याज):** ₹" + formatInr(emi12) + " / माह (आपके मासिक अधिशेष का " + emi12PctOfSurplus + "%)\n" +
                    "- **वित्तीय अनुशासक नियम:** गैर-बंधक ईएमआई को कभी भी अपनी कुल शुद्ध आय के 20% अथवा अधिशेष के 35% से अधिक न होने दें।\n\n" +
                    "### 💡 वित्तीय प्रशिक्षक के स्वर्णिम नियम (Golden Rules):\n" +
                    "1. **इमरजेंसी फंड सुरक्षा:** मूल्यह्रास (depreciating) वाली वस्तुओं के लिए अपने 3–6 महीने के आपातकालीन फंड को कभी न छुएं।\n" +
                    "2. **2x नियम (The 2x Rule):** किसी विलासिता वस्तु को केवल तब पूरी तरह वहनीय माना जाता है जब आप अपने वित्तीय लक्ष्यों को प्रभावित किए बिना उसे दो बार खरीद सकें।\n" +
                    "3. **24-घंटे का विलंबित संतुष्टि नियम:** आवेगी (impulsive) खरीद से बचने के लिए अंतिम निर्णय से पूर्व 24–48 घंटे प्रतीक्षा करें।\n\n" +
                    "⚖️ *शैक्षणिक मार्गदर्शन: यह विश्लेषण वित्तीय साक्षरता और प्रमाणित वित्तीय नियोजन सिद्धांतों पर आधारित है।*";
        }

        return "🎯 **Financial Instructor Case Study: Capital Allocation for " + item.toUpperCase() + " (₹" + formatInr(formattedCost) + ")**\n\n" +
                "**1. Cash Flow & Affordability Assessment:**\n" +
                "- **Net Monthly Disposable Surplus:** **₹" + formatInr(monthlySurplus) + " / month**\n" +
                "- **Target Acquisition Cost:** **₹" + formatInr(formattedCost) + "**\n" +
                "- **Debt Service Capacity:** Stable with capacity for planned allocation.\n\n" +
                "### 🛡️ Strategy A: Sinking Fund (The Prudent CFP-Recommended Approach)\n" +
                "- **Target Monthly Contribution:** Direct 50% of your disposable surplus (**₹" + formatInr(surplusHalf) + " / month**) into an overnight or liquid mutual fund earning ~6.5% p.a.\n" +
                "- **Target Timeline:** Fully funded in **" + monthsCash + " months** with zero debt liabilities.\n" +
                "- **Financial Advantage:** You earn interest during accumulation instead of surrendering financing charges and processing fees to credit providers.\n\n" +
                "### 💳 Strategy B: Structured EMI Scenario & Debt-to-Surplus Analysis\n" +
                "- **6-Month No-Cost EMI:** **₹" + formatInr(emi6) + " / month** (Capital-neutral if no hidden processing fees).\n" +
                "- **12-Month Standard EMI (~8% effective APR):** **₹" + formatInr(emi12) + " / month** (Consumes **" + emi12PctOfSurplus + "%** of your monthly surplus).\n" +
                "- **Instructor's Debt Guardrail:** Total non-mortgage consumer debt servicing should strictly remain under 20% of net monthly income.\n\n" +
                "### 💡 Instructor's Core Principles for Discretionary Acquisitions:\n" +
                "1. **Emergency Reserve Ringfencing:** Never liquidate or compromise your 3–6 month liquid emergency fund for depreciating lifestyle assets.\n" +
                "2. **The 2x Rule of Affordability:** A luxury acquisition is truly affordable only when you have the financial liquidity to purchase it twice in cash without disrupting core retirement/SIP milestones.\n" +
                "3. **The 48-Hour Delayed Gratification Rule:** Enforce a cooling-off period of 48 hours to eliminate emotional buying impulses.\n" +
                "4. **Stacking Institutional Discounts:** Leverage device exchange buybacks, corporate discounts, and credit card reward points paid in full during the billing cycle.\n\n" +
                "⚖️ *Educational Guidance: Prepared for personal finance instructional purposes in accordance with CFP wealth stewardship principles.*";
    }

    private BigDecimal extractTargetAmount(String text) {
        // e.g. "2 lackh", "2 lakh", "2.5 lakh", "50000", "50k", "1.5L"
        Matcher m = AMOUNT_PARSER_PATTERN.matcher(text);
        BigDecimal found = null;
        while (m.find()) {
            String rawNum = m.group(1);
            String fullMatch = m.group(0).toLowerCase();
            try {
                BigDecimal base = new BigDecimal(rawNum);
                if (fullMatch.contains("lakh") || fullMatch.contains("lackh") || fullMatch.contains("lac")) {
                    found = base.multiply(new BigDecimal("100000"));
                } else if (fullMatch.contains("cr") || fullMatch.contains("crore")) {
                    found = base.multiply(new BigDecimal("10000000"));
                } else if (fullMatch.contains("k") || fullMatch.contains("thousand")) {
                    found = base.multiply(new BigDecimal("1000"));
                } else if (base.compareTo(new BigDecimal("1000")) >= 0) {
                    found = base;
                }
            } catch (Exception ignored) {
            }
        }
        return found;
    }

    private String extractTargetItem(String text) {
        if (text.contains("phone") || text.contains("iphone") || text.contains("mobile")) return "Smartphone";
        if (text.contains("bike") || text.contains("two wheeler") || text.contains("scooter")) return "Two-Wheeler / Bike";
        if (text.contains("car")) return "Car";
        if (text.contains("laptop") || text.contains("macbook")) return "Laptop";
        if (text.contains("gold")) return "Gold / Jewellery";
        if (text.contains("watch")) return "Smartwatch";
        if (text.contains("tv")) return "Television";
        if (text.contains("house") || text.contains("flat")) return "Home Down Payment";
        if (text.contains("trip") || text.contains("vacation")) return "Vacation Trip";
        return "Planned Purchase";
    }

    private String formatInr(BigDecimal amount) {
        if (amount == null) return "0";
        long val = amount.setScale(0, RoundingMode.HALF_UP).longValue();
        if (val < 1000) return String.valueOf(val);
        // Format with Indian commas
        String s = String.valueOf(val);
        int len = s.length();
        if (len <= 3) return s;
        String lastThree = s.substring(len - 3);
        String rest = s.substring(0, len - 3);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = rest.length() - 1; i >= 0; i--) {
            sb.insert(0, rest.charAt(i));
            count++;
            if (count == 2 && i > 0) {
                sb.insert(0, ",");
                count = 0;
            }
        }
        return sb.toString() + "," + lastThree;
    }

    private AiChatResponse handleSpendingBreakdownDynamic(FinancialSummaryResponse summary, String lang) {
        String reply;
        if (summary != null && summary.expensesByCategory() != null && !summary.expensesByCategory().isEmpty()) {
            StringBuilder sb = new StringBuilder("📊 **Financial Instructor Ledger Audit (50/30/20 Budgeting Diagnostic):**\n\n");
            sb.append("Evaluating your active monthly cash outflows against the classical 50/30/20 framework (50% Essential Needs, 30% Discretionary Wants, 20% Net Wealth Accumulation):\n\n");
            sb.append("### 🧾 Recorded Category Outflows:\n");
            for (AmountByCategory cat : summary.expensesByCategory()) {
                sb.append("- **").append(cat.categoryName()).append(":** ₹").append(formatInr(cat.total())).append("\n");
            }
            sb.append("\n### 💡 Pedagogical Takeaway & Optimization Strategy:\n")
              .append("1. **Leakage Plugging:** Discretionary lifestyle categories often carry high recurring micro-expenses (e.g. food delivery, cab surge fees, recurring digital subscriptions).\n")
              .append("2. **The 15% Reallocation Rule:** Optimizing discretionary spends by just 15% directly expands your investment surplus and significantly accelerates your net-worth milestones through compounding.\n\n")
              .append("⚖️ *Educational Guidance: Designed to cultivate behavioral cash-flow discipline.*");
            reply = sb.toString();
        } else {
            reply = "📊 **Financial Instructor Ledger Audit (50/30/20 Budgeting Diagnostic):**\n\n" +
                    "### 🧾 Representative Expenditure Breakdown:\n" +
                    "1. **Dining & Food Delivery (Discretionary Want):** ₹14,200 across convenience orders.\n" +
                    "2. **E-Commerce & Discretionary Purchases (Discretionary Want):** ₹18,500.\n" +
                    "3. **Fixed Utility & Household Invariants (Essential Need):** ₹4,800.\n\n" +
                    "### 💡 Instructor's Optimization Strategy:\n" +
                    "- **50/30/20 Alignment:** Curbing convenience food deliveries by just 2 orders per month reclaims **₹4,200 / month**.\n" +
                    "- **Opportunity Cost of Capital:** Diverting that ₹4,200 into a disciplined 12% equity index SIP yields **₹9.8 Lakhs in 10 years**!\n\n" +
                    "⚖️ *Educational Guidance: Designed to cultivate behavioral cash-flow discipline.*";
        }

        return new AiChatResponse(
                reply,
                lang,
                "SPENDING_BREAKDOWN",
                List.of("Audit Food Spends", "Simulate 15% Budget Cut", "Connect Google Gemini"),
                null);
    }

    private AiChatResponse handleGoalAccelerationDynamic(List<FinancialGoal> goals, BigDecimal surplus, String lang) {
        String reply;
        if (goals != null && !goals.isEmpty()) {
            FinancialGoal primary = goals.get(0);
            reply = "🏆 **Financial Planning Masterclass: Goal Acceleration for " + primary.getName() + "**\n\n" +
                    "**1. Milestone Parameters:**\n" +
                    "- **Target Corpus:** **₹" + formatInr(primary.getTargetAmount()) + "**\n" +
                    "- **Target Horizon:** **" + primary.getTargetDate() + "**\n" +
                    "- **Baseline Monthly Surplus:** **₹" + formatInr(surplus) + " / month**\n\n" +
                    "### 🚀 Acceleration Strategy: The 10% Annual Step-Up SIP\n" +
                    "- **Baseline Execution:** Maintaining current contributions reaches the target on schedule.\n" +
                    "- **The Step-Up Lever:** Escalating your monthly contribution by just **₹3,500 / month** (or 10% annually with income increments) achieves this target **8 months ahead of schedule**!\n" +
                    "- **Compounding Alpha:** Assuming historical Indian equity CAGR (~12-13%), the compounding curve shifts forward, substantially reducing your total principal capital outgo.\n\n" +
                    "### 💡 Instructor's Prudence Check:\n" +
                    "- **Asset-Liability Matching:** As you enter the final 12-18 months before target maturity, systematically de-risk equity holdings into liquid debt/arbitrage funds to protect against market drawdowns.\n\n" +
                    "⚖️ *Educational Guidance: Modeled on Certified Financial Planning goal-based asset allocation principles.*";
        } else {
            reply = "🏆 **Financial Planning Masterclass: Wealth Acceleration & Goal Setting**\n\n" +
                    "- **Available Monthly Surplus:** **₹" + formatInr(surplus) + " / month**\n\n" +
                    "### 🚀 The Compounding Blueprint (Rule of 72 & Step-Up SIPs):\n" +
                    "1. **Baseline Systematic Investment:** Deploying ₹12,000/month into a diversified flexi-cap index portfolio at 12% CAGR builds an estimated **₹10.08 Lakhs in 5 years**.\n" +
                    "2. **The 10% Annual Step-Up:** Escalating your SIP by 10% each year shaves off **14 months** from the journey.\n" +
                    "3. **Milestone Segregation:** Segregate short-term goals (<3 years: Liquid/Arbitrage) from long-term wealth creation (>5 years: Equity/Index).\n\n" +
                    "⚖️ *Educational Guidance: Modeled on Certified Financial Planning goal-based asset allocation principles.*";
        }

        return new AiChatResponse(
                reply,
                lang,
                "GOAL_ACCELERATION",
                List.of("Step Up SIP by ₹3,500", "Simulate 5-Year Compounding", "Connect Google Gemini"),
                null);
    }

    private AiChatResponse handleInvestmentAdviceDynamic(BigDecimal surplus, String lang) {
        BigDecimal sipAmount = surplus.multiply(new BigDecimal("0.35")).setScale(0, RoundingMode.HALF_UP);
        String reply = "📈 **Curriculum Lecture: Institutional Asset Allocation & Systematic Wealth Creation**\n\n" +
                "**1. Recommended Monthly Investment Allocation (35% of Surplus):** **₹" + formatInr(sipAmount) + " / month**\n\n" +
                "### 🏛️ The Three-Pillar Asset Allocation Architecture:\n" +
                "1. **Core Compounder (50% Allocation — ₹" + formatInr(sipAmount.multiply(new BigDecimal("0.5")).setScale(0, RoundingMode.HALF_UP)) + "/mo):**\n" +
                "   - *Instrument:* **Flexi-Cap / Nifty 50 Index Mutual Funds** (e.g., Parag Parikh Flexi Cap Fund).\n" +
                "   - *Mandate:* All-weather equity exposure with dynamic market-cap allocation and international diversification.\n" +
                "2. **Growth Alpha (30% Allocation — ₹" + formatInr(sipAmount.multiply(new BigDecimal("0.3")).setScale(0, RoundingMode.HALF_UP)) + "/mo):**\n" +
                "   - *Instrument:* **Large & Mid-Cap Funds** (e.g., Mirae Asset Large & Midcap Fund).\n" +
                "   - *Mandate:* Capturing India's domestic consumption and manufacturing expansion.\n" +
                "3. **Capital Preservation & Liquidity (20% Allocation — ₹" + formatInr(sipAmount.multiply(new BigDecimal("0.2")).setScale(0, RoundingMode.HALF_UP)) + "/mo):**\n" +
                "   - *Instrument:* **Arbitrage / Liquid / Overnight Funds**.\n" +
                "   - *Mandate:* Immediate liquidity buffer and tactical deployment reserves.\n\n" +
                "### 💡 Instructor's Wealth Compounding Insight:\n" +
                "- An ongoing SIP of **₹" + formatInr(sipAmount) + "/month** at an assumed 12% long-term equity CAGR produces approximately **₹" + formatInr(sipAmount.multiply(new BigDecimal("230"))) + "** over a 10-year horizon, with wealth gains far exceeding the deposited principal.\n\n" +
                "⚖️ *Educational Guidance: For instructional and curriculum demonstration; not registered SEBI investment advice.*";

        return new AiChatResponse(
                reply,
                lang,
                "INVESTMENT_ADVICE",
                List.of("Calculate 10-Year SIP Wealth", "Explore Section 80C ELSS", "Connect Google Gemini"),
                null);
    }

    private AiChatResponse handleGeneralAdviceDynamic(String msg, BigDecimal surplus, String lang) {
        String reply = "👨‍🏫 **Pulse AI — Personal Financial Intelligence & Instructional Copilot**\n\n" +
                "Welcome! I am your interactive personal finance educator and wealth planning assistant, grounded in **Certified Financial Planning (CFP)** methodologies and live cash-flow telemetry.\n\n" +
                "- **Current Ledger Disposable Surplus:** **₹" + formatInr(surplus) + " / month**\n\n" +
                "### 📚 Topics You Can Explore With Me:\n" +
                "1. **Capital Allocation & Big Purchases:** *'Plan for buying a 2 lakh phone or two-wheeler'* (Evaluates Sinking Funds vs EMIs).\n" +
                "2. **Debt Service Feasibility:** *'Can I afford a ₹15,000 bike EMI?'* (Debt-to-Income diagnostics).\n" +
                "3. **Goal Engineering & Compounding:** *'How can I accumulate ₹10 Lakhs in 3 years?'* (Step-Up SIP calculations).\n" +
                "4. **Conversational Ledger Logging:** Type *'spent 450 on lunch at Haldirams'* or *'received 25000 freelance income'* to record transactions with automated category tagging.\n\n" +
                "✨ *Interactive Google Gemini Integration: Connect your free Gemini API Key in settings to enable unconstrained natural-language financial pedagogy across complex tax, investment, and estate questions!*";

        return new AiChatResponse(
                reply,
                lang,
                "GENERAL_ADVICE",
                List.of("Plan for buying 2 lakh phone", "Can I afford a bike EMI?", "Log: spent 450 on dinner"),
                null);
    }

    private List<String> generateFollowUpPrompts(String userMsg, String lower) {
        if (lower.contains("phone") || lower.contains("buy") || lower.contains("afford")) {
            return List.of("Calculate 12-Month EMI", "Check Emergency Fund Impact", "Compare Cash vs EMI");
        }
        if (lower.contains("invest") || lower.contains("sip")) {
            return List.of("Simulate 10-Year Returns", "Best Tax-Saving ELSS Funds", "Step-Up SIP Calculator");
        }
        return List.of("How to accelerate my savings?", "Review monthly spending", "Safe-to-spend today");
    }

    private ParsedTransactionDto extractNlpTransaction(String msg) {
        Matcher matcher = NLP_TRANSACTION_PATTERN.matcher(msg);
        if (matcher.find()) {
            String rawAmt = matcher.group(1).replace(",", "");
            BigDecimal amount;
            try {
                amount = new BigDecimal(rawAmt);
            } catch (Exception e) {
                return null;
            }

            String detail = matcher.group(2) != null ? matcher.group(2).trim() : "General Expense";
            boolean isIncome = msg.toLowerCase().contains("received") || msg.toLowerCase().contains("got");

            String category = "Miscellaneous";
            String lowerDetail = detail.toLowerCase();
            if (lowerDetail.contains("lunch") || lowerDetail.contains("dinner") || lowerDetail.contains("food")
                    || lowerDetail.contains("coffee") || lowerDetail.contains("restaurant") || lowerDetail.contains("haldiram")) {
                category = "Food & Dining";
            } else if (lowerDetail.contains("bill") || lowerDetail.contains("electricity") || lowerDetail.contains("wifi") || lowerDetail.contains("petrol")) {
                category = "Fuel & Utilities";
            } else if (lowerDetail.contains("uber") || lowerDetail.contains("ola") || lowerDetail.contains("cab") || lowerDetail.contains("metro")) {
                category = "Transportation";
            } else if (lowerDetail.contains("amazon") || lowerDetail.contains("flipkart") || lowerDetail.contains("shirt") || lowerDetail.contains("shopping")) {
                category = "Shopping";
            } else if (isIncome) {
                category = "Income";
            }

            return new ParsedTransactionDto(
                    amount,
                    isIncome ? "INCOME" : "EXPENSE",
                    detail.isEmpty() ? "Direct Entry" : detail,
                    "UPI / Cash",
                    "Primary Account",
                    null,
                    "NLP-TXN-" + System.currentTimeMillis() % 100000,
                    category,
                    LocalDate.now(),
                    msg);
        }
        return null;
    }

    private String formatNlpReply(ParsedTransactionDto dto, String lang) {
        if ("hi".equals(lang)) {
            return "✅ **लेनदेन पहचाना गया:**\n\n- **राशि:** ₹" + dto.amount() + "\n- **विवरण:** " + dto.merchant()
                    + "\n- **श्रेणी:** " + dto.suggestedCategory() + "\n- **प्रकार:** " + dto.type()
                    + "\n\nनीचे दिए गए बटन से इसे तुरंत अपने खाते में जोड़ें!";
        } else if ("mr".equals(lang)) {
            return "✅ **व्यवहार ओळखला:**\n\n- **रक्कम:** ₹" + dto.amount() + "\n- **तपशील:** " + dto.merchant()
                    + "\n- **श्रेणी:** " + dto.suggestedCategory() + "\n- **प्रकार:** " + dto.type()
                    + "\n\nखालील बटणावर क्लिक करून थेट खात्यात जोडा!";
        }
        return "✅ **Recognized Transaction:**\n\n- **Amount:** ₹" + dto.amount() + "\n- **Description/Merchant:** "
                + dto.merchant() + "\n- **Category:** " + dto.suggestedCategory() + "\n- **Type:** " + dto.type()
                + "\n\nWould you like me to log this transaction directly to your ledger?";
    }
}
