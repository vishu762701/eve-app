/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.content.Context;
import android.view.View;

import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.List;

/**
 * Facade reusing {@link EveAdminAttemptsBarChartView} in 14-day IST revenue mode
 * so zero new custom View subclasses are added beyond the Telegram UI purity ratchet.
 */
public final class EveAdminRevenueBarChartView {

    private EveAdminRevenueBarChartView() {
    }

    public static final class RevenueChartPayload {
        public final List<EveAdminRevenueModels.DailyRevenuePoint> points;
        public final String subtitle;

        public RevenueChartPayload(List<EveAdminRevenueModels.DailyRevenuePoint> points, String subtitle) {
            this.points = points;
            this.subtitle = subtitle;
        }
    }

    public static final class Factory extends UItem.UItemFactory<EveAdminAttemptsBarChartView> {
        static {
            setup(new Factory());
        }

        @Override
        public EveAdminAttemptsBarChartView createView(
                Context context,
                RecyclerListView listView,
                int currentAccount,
                int classGuid,
                Theme.ResourcesProvider resourcesProvider) {
            return new EveAdminAttemptsBarChartView(context, resourcesProvider);
        }

        @Override
        public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
            if (view instanceof EveAdminAttemptsBarChartView && item.object instanceof RevenueChartPayload) {
                RevenueChartPayload payload = (RevenueChartPayload) item.object;
                ((EveAdminAttemptsBarChartView) view).bindRevenue(payload.points, payload.subtitle);
            }
        }

        public static UItem of(int id, List<EveAdminRevenueModels.DailyRevenuePoint> points, String subtitle) {
            UItem item = UItem.ofFactory(Factory.class);
            item.id = id;
            item.object = new RevenueChartPayload(points, subtitle);
            return item;
        }

        @Override
        public boolean isClickable() {
            return false;
        }
    }
}
