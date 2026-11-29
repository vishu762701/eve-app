package org.telegram.ui.eve.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * T7 Robolectric tests verifying T4/T6 class splits and Android UI chrome helpers.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, application = Application.class)
public class EveAdminChromeT7Test {

    @Test
    public void t4AndT6SplitClassesAndFragmentsExist() throws Exception {
        ClassLoader cl = EveAdminChromeT7Test.class.getClassLoader();
        String[] requiredClasses = {
                "org.telegram.ui.eve.admin.EveAdminDialogUi",
                "org.telegram.ui.eve.admin.EveAdminExamDialogs",
                "org.telegram.ui.eve.admin.EveAdminQuestionDialogs",
                "org.telegram.ui.eve.admin.EveAdminOperationsDialogs",
                "org.telegram.ui.eve.admin.EveAdminAvatarChrome",
                "org.telegram.ui.eve.admin.EveAdminFormatting",
                "org.telegram.ui.eve.admin.EveAdminRepoCore",
                "org.telegram.ui.eve.admin.EveAdminExamsRepository",
                "org.telegram.ui.eve.admin.EveAdminStudentsRepository",
                "org.telegram.ui.eve.admin.EveAdminRevenueRepository",
                "org.telegram.ui.eve.admin.EveAdminContentRepository",
                "org.telegram.ui.eve.admin.EveAdminSystemRepository",
                "org.telegram.ui.eve.admin.EveAdminExamModels",
                "org.telegram.ui.eve.admin.EveAdminUserModels",
                "org.telegram.ui.eve.admin.EveAdminRevenueModels",
                "org.telegram.ui.eve.admin.EveAdminContentModels",
                "org.telegram.ui.eve.admin.EveAdminSystemModels",
                "org.telegram.ui.eve.admin.EveAdminGeneratedTestsReviewFragment",
                "org.telegram.ui.eve.admin.EveAdminModerationInboxFragment",
                "org.telegram.ui.eve.admin.EveAdminIncidentsBoardFragment",
                "org.telegram.ui.Components.VectorAvatarThumbDrawable"
        };
        for (String name : requiredClasses) {
            assertNotNull("Missing class " + name, Class.forName(name, false, cl));
        }
    }

    @Test
    public void t6_appendConfigDiffLine_formatsOnlyChangedValuesAndBoundsLength() {
        StringBuilder diff = new StringBuilder();
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "OFF");
        assertEquals("", diff.toString());

        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Mode", "OFF", "ON");
        EveAdminUiChrome.appendConfigDiffLine(diff, "Maintenance Banner", "", "Scheduled downtime");
        String veryLong = "1234567890123456789012345678901234567890123456789012345678901234567890";
        EveAdminUiChrome.appendConfigDiffLine(diff, "Master Prompt", "Old", veryLong);

        String out = diff.toString();
        assertTrue(out.contains("• Maintenance Mode: OFF -> ON"));
        assertTrue(out.contains("• Maintenance Banner: (empty) -> Scheduled downtime"));
        assertTrue(out.contains("• Master Prompt: Old -> "));
        assertTrue(out.contains("..."));
        assertFalse(out.contains(veryLong));
    }
}
