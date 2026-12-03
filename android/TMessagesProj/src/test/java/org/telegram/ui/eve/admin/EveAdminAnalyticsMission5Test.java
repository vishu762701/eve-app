package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.location.Location;

import androidx.core.util.Consumer;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.telegram.messenger.ILocationServiceProvider;
import org.telegram.messenger.LocationController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.Components.IconBackgroundColors;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.eve.auth.EveBackendClient;
import org.telegram.utils.localization.Localization;

import java.util.ArrayList;
import java.util.List;

/**
 * Mission 5 regression suite covering the 5 admin analytics & quality endpoints/models/parsers
 * and pure Telegram UI cell factory contracts (`SettingCell`, `asSlideView`, `asButtonCheck`).
 */
@RunWith(RobolectricTestRunner.class)
@Config(
        sdk = 35,
        manifest = Config.NONE,
        application = Application.class,
        shadows = {
                EveAdminAnalyticsMission5Test.ShadowConnectionsManager.class,
                EveAdminAnalyticsMission5Test.ShadowMessagesStorage.class,
                EveAdminAnalyticsMission5Test.ShadowLocalization.class,
                EveAdminAnalyticsMission5Test.ShadowLocationController.class
        }
)
public class EveAdminAnalyticsMission5Test {

    @Implements(ConnectionsManager.class)
    public static class ShadowConnectionsManager {
        @Implementation
        public static int native_isTestBackend(int currentAccount) {
            return 0;
        }

        @Implementation
        public static int native_getCurrentTime(int currentAccount) {
            return (int) (System.currentTimeMillis() / 1000L);
        }

        @Implementation
        public static long native_getCurrentTimeMillis(int currentAccount) {
            return System.currentTimeMillis();
        }

        @Implementation
        public static int native_getConnectionState(int currentAccount) {
            return 0;
        }

        @Implementation
        public static int native_getCurrentDatacenterId(int currentAccount) {
            return 1;
        }

        @Implementation
        public static boolean native_isBindedToActionBar(int currentAccount) {
            return false;
        }

        @Implementation
        public void applyCountryPortNumber(int currentAccount) {
        }

        @Implementation
        public void setIsUpdating(boolean value) {
        }
    }

    @Implements(MessagesStorage.class)
    public static class ShadowMessagesStorage {
        @Implementation
        public void __constructor__(int account) {
        }

        @Implementation
        public void loadDatabase(boolean fromCreate) {
        }
    }

    @Implements(Localization.class)
    public static class ShadowLocalization {
        @Implementation
        public static void init(Context context) {
        }
    }

    @Implements(LocationController.class)
    public static class ShadowLocationController {
        @Implementation
        public void __constructor__(int account) {
        }

        @Implementation
        public void init() {
        }

        @Implementation
        public static ILocationServiceProvider getLocationServiceProvider() {
            return new ILocationServiceProvider() {
                @Override
                public void init(Context context) {
                }

                @Override
                public ILocationServiceProvider.ILocationRequest onCreateLocationRequest() {
                    return null;
                }

                @Override
                public void getLastKnownLocation(Consumer<Location> callback) {
                }

                @Override
                public void requestLocationUpdates(ILocationServiceProvider.ILocationRequest request, ILocationServiceProvider.ILocationListener locationListener) {
                }

                @Override
                public void removeLocationUpdates(ILocationServiceProvider.ILocationListener locationListener) {
                }

                @Override
                public void checkLocationSettings(ILocationServiceProvider.ILocationRequest request, Consumer<Integer> callback) {
                }

                @Override
                public ILocationServiceProvider.IMapApiClient onCreateLocationServicesAPI(Context context, ILocationServiceProvider.IAPIConnectionCallbacks connectionCallbacks, ILocationServiceProvider.IAPIOnConnectionFailedListener failedListener) {
                    return null;
                }

                @Override
                public boolean checkServices() {
                    return false;
                }
            };
        }
    }

    @Test
    public void analyticsRepository_fetchesAllFiveRoutesAndParsesBreakdownFields() throws Exception {
        List<String> calls = new ArrayList<>();
        EveBackendClient client = new EveBackendClient("https://eve-backend.anyqueairdrop.workers.dev", (method, url, token, body) -> {
            calls.add(method + " " + url);
            if (url.contains("/api/admin/analytics/weak-topics")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"topics\":["
                        + "{\"topic\":\"Polity\",\"totalAnswers\":24,\"correctCount\":6,\"wrongCount\":16,\"unattemptedCount\":2,\"accuracyPct\":25.0,\"wrongRatePct\":66.7,\"avgTimeSeconds\":12.4}"
                        + "]}}");
            }
            if (url.contains("/api/admin/analytics/funnel")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"totalUsers\":210,\"totalStudents\":180,\"studentsStarted\":140,\"studentsCompleted\":110,\"repeatStudents\":45,"
                        + "\"activeStudents7d\":90,\"activeStudents30d\":135,\"totalSessionsStarted\":160,\"totalCompletedAttempts\":120,\"abandonedSessions\":40,"
                        + "\"activationRatePct\":61.1,\"sessionCompletionRatePct\":75.0,\"repeatAttemptRatePct\":40.9,\"retention7dPct\":50.0,\"retention30dPct\":75.0,"
                        + "\"perExamFunnel\":[{\"examId\":\"ex_ssc\",\"examName\":\"SSC CGL\",\"sessionsStarted\":80,\"completedAttempts\":64,\"completionRatePct\":80.0}]"
                        + "}}");
            }
            if (url.contains("/api/admin/analytics/question-quality")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{\"questions\":["
                        + "{\"questionId\":\"q_77\",\"examId\":\"ex_ssc\",\"examName\":\"SSC CGL\",\"questionNumber\":12,\"questionText\":\"Solve x^2=9\",\"topic\":\"Algebra\","
                        + "\"attempts\":30,\"wrongCount\":21,\"unattemptedCount\":3,\"accuracyPct\":20.0,\"errorRatePct\":70.0,\"skipRatePct\":10.0,\"avgTimeSeconds\":4.1,"
                        + "\"reportCount\":3,\"openReportCount\":2,\"flags\":[\"student_flagged\",\"high_error_rate\",\"anomaly_too_fast\"],\"severityScore\":320.0}"
                        + "]}}");
            }
            if (url.contains("/api/admin/analytics/content-gaps")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"totalActiveExams\":14,\"missingSyllabusCount\":3,\"zeroQuestionBankCount\":2,\"failedGenerationCount\":1,\"zeroAttemptsCount\":4,\"pendingReviewTestsCount\":5,"
                        + "\"missingSyllabus\":[{\"id\":\"ex_upsc\",\"examName\":\"UPSC GS\",\"category\":\"UPSC\"}],"
                        + "\"zeroQuestionBank\":[{\"id\":\"ex_bank\",\"examName\":\"IBPS PO\",\"category\":\"Banking\"}],"
                        + "\"failedGeneration\":[{\"id\":\"ex_rail\",\"examName\":\"RRB NTPC\",\"category\":\"Railways\",\"error\":\"Timeout\"}],"
                        + "\"zeroAttempts\":[]"
                        + "}}");
            }
            if (url.contains("/api/admin/analytics/revenue")) {
                return new EveBackendClient.HttpResponse(200, "{\"success\":true,\"data\":{"
                        + "\"currency\":\"INR\",\"grossRevenueInr\":19800,\"last7dRevenueInr\":1980,\"last14dRevenueInr\":3960,\"last30dRevenueInr\":7920,"
                        + "\"totalOrders\":215,\"paidOrdersCount\":200,\"failedOrdersCount\":10,\"pendingOrdersCount\":3,\"refundedOrdersCount\":2,"
                        + "\"orderSuccessRatePct\":95.2,\"activeSubscribers\":140,\"lifetimeSubscribers\":25,\"expiringSoon7d\":8,"
                        + "\"daily14dBreakdown\":[{\"date\":\"2026-12-02\",\"revenueInr\":495,\"paidCount\":5}]"
                        + "}}");
            }
            return new EveBackendClient.HttpResponse(404, "{\"success\":false}");
        });

        EveAdminRepository repo = new EveAdminRepository(client);

        List<EveAdminModels.WeakTopicItem> topics = repo.fetchWeakTopics("jwt", "ex_ssc");
        assertEquals(1, topics.size());
        assertEquals("Polity", topics.get(0).topic);
        assertEquals(25.0, topics.get(0).accuracyPct, 0.01);

        EveAdminModels.FunnelAnalyticsData funnel = repo.fetchFunnelAnalytics("jwt");
        assertEquals(180, funnel.totalStudents);
        assertEquals(1, funnel.perExamFunnel.size());
        assertEquals("SSC CGL", funnel.perExamFunnel.get(0).examName);
        assertEquals(80.0, funnel.perExamFunnel.get(0).completionRatePct, 0.01);

        List<EveAdminModels.QuestionQualityItem> quality = repo.fetchQuestionQuality("jwt", "ex_ssc", 25);
        assertEquals(1, quality.size());
        assertEquals("q_77", quality.get(0).questionId);
        assertEquals(2, quality.get(0).openReportCount);
        assertTrue(quality.get(0).flagsSummary.contains("Flagged"));

        EveAdminModels.ContentGapsData gaps = repo.fetchContentGaps("jwt");
        assertEquals(14, gaps.totalActiveExams);
        assertEquals("IBPS PO", gaps.zeroQuestionBank.get(0).examName);
        assertEquals("Timeout", gaps.failedGeneration.get(0).detail);

        EveAdminModels.RevenueAnalyticsData rev = repo.fetchRevenueAnalytics("jwt");
        assertEquals(19800L, rev.grossRevenueInr);
        assertEquals(3960L, rev.last14dRevenueInr);
        assertEquals(2, rev.refundedOrdersCount);
        assertEquals(1, rev.daily14dBreakdown.size());
        assertEquals("2026-12-02", rev.daily14dBreakdown.get(0).date);
        assertEquals(5, rev.daily14dBreakdown.get(0).paidCount);

        assertEquals(5, calls.size());
    }

    @Test
    public void pureTelegramCellContracts_createSettingSlideAndAvatarRowsSafely() {
        assertNotNull(ApplicationProvider.getApplicationContext());
        UItem setting = SettingsActivity.SettingCell.Factory.of(
                101,
                IconBackgroundColors.BLUE.top, IconBackgroundColors.BLUE.bottom,
                R.drawable.msg_stats,
                "Weak Topics",
                "Lowest accuracy subjects",
                "25.0%");
        assertNotNull(setting);
        assertEquals(101, setting.id);

        UItem slide = UItem.asSlideView(new String[]{"7 Days", "30 Days", "All Time"}, 0, idx -> {});
        assertNotNull(slide);

        UItem check = UItem.asButtonCheck(102, "Apply Permission", "Toggle admin right").setChecked(true);
        assertTrue(check.checked);
        assertFalse(EveAdminModels.QuestionQualityItem.parseList(null).size() > 0);
    }
}
