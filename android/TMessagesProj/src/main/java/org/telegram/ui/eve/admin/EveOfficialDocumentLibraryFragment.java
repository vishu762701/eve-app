/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.ui.eve.admin;

import android.content.Context;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Part 3 R15: Telegram-native searchable Official Document Library screen reusing existing
 * {@code /api/admin/ai/syllabus-updates} and {@code /api/admin/ai/syllabus-updates/:id/decision}
 * routes for pending official updates, review, approval, and dismissal.
 */
public class EveOfficialDocumentLibraryFragment extends BaseFragment {

    private final EveAdminRepository repo = EveAdminRepository.getInstance();
    private final List<JSONObject> allUpdates = new ArrayList<>();
    private final List<JSONObject> filteredUpdates = new ArrayList<>();
    private RecyclerListView.SelectionAdapter adapter;
    private String searchQuery = "";
    private boolean destroyed = false;

    @Override
    public View createView(Context context) {
        Theme.ResourcesProvider rp = getResourceProvider();
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
        actionBar.setTitle("Official Document Library");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, rp));

        EditTextBoldCursor searchBox = new EditTextBoldCursor(context);
        searchBox.setHint("Filter by exam, board, or subject...");
        searchBox.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        searchBox.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
        searchBox.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, rp));
        searchBox.setSingleLine(true);
        searchBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        searchBox.setBackground(Theme.createRoundRectDrawable(
                dp(10), Theme.getColor(Theme.key_windowBackgroundWhite, rp)));
        searchBox.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                applyFilter();
            }
        });
        root.addView(searchBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44, 12, 10, 12, 8));

        RecyclerListView listView = new RecyclerListView(context, rp);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                return true;
            }

            @Override
            public int getItemCount() {
                return filteredUpdates.size();
            }

            @NonNull
            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                TextView row = new TextView(parent.getContext());
                row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
                row.setPadding(dp(16), dp(12), dp(16), dp(12));
                row.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, rp));
                row.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(row);
            }

            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                if (position < 0 || position >= filteredUpdates.size()) return;
                JSONObject item = filteredUpdates.get(position);
                TextView tv = (TextView) holder.itemView;
                String title = item.optString("detectedExamName", item.optString("fileName", "Official PDF"));
                String board = item.optString("boardName", "");
                String status = item.optString("status", "pending");
                int year = item.optInt("officialYear", 0);
                tv.setText(title + (year > 0 ? (" (" + year + ")") : "")
                        + "\n" + board + " \u2022 Status: " + status);
                tv.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, rp));
            }
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= filteredUpdates.size()) return;
            showDecisionDialog(filteredUpdates.get(position));
        });
        root.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        fragmentView = root;
        loadUpdates();
        return fragmentView;
    }

    private void loadUpdates() {
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject result) {
                if (destroyed) return;
                allUpdates.clear();
                JSONObject data = result != null ? result.optJSONObject("data") : null;
                JSONArray arr = data != null ? data.optJSONArray("updates") : null;
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o != null) allUpdates.add(o);
                    }
                }
                applyFilter();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed && BulletinFactory.canShowBulletin(EveOfficialDocumentLibraryFragment.this)) {
                    BulletinFactory.of(EveOfficialDocumentLibraryFragment.this).createErrorBulletin(
                            !TextUtils.isEmpty(message) ? message : "Could not load official updates.").show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = repo.exams.listPendingSyllabusUpdates(token, "pending", 50);
            repo.postSuccess(cb, res);
        });
    }

    private void applyFilter() {
        filteredUpdates.clear();
        for (JSONObject o : allUpdates) {
            if (searchQuery.isEmpty()) {
                filteredUpdates.add(o);
                continue;
            }
            String hay = (o.optString("detectedExamName", "") + " "
                    + o.optString("boardName", "") + " "
                    + o.optString("detectedSubject", "")).toLowerCase(Locale.US);
            if (hay.contains(searchQuery)) {
                filteredUpdates.add(o);
            }
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void showDecisionDialog(@NonNull JSONObject item) {
        if (getParentActivity() == null) return;
        final String updateId = item.optString("id", "");
        final String matchedExamId = item.optString("matchedExamId", "");
        if (updateId.isEmpty()) return;
        new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle(item.optString("detectedExamName", "Official Update"))
                .setMessage("Source: " + item.optString("sourceUrl", "") + "\nFile: " + item.optString("fileName", ""))
                .setPositiveButton("Approve", (d, w) -> sendDecision(updateId, "approve", matchedExamId))
                .setNeutralButton("Dismiss", (d, w) -> sendDecision(updateId, "dismiss", ""))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sendDecision(@NonNull String updateId, @NonNull String decision, @NonNull String examId) {
        EveAdminRepository.ResultCallback<JSONObject> cb = new EveAdminRepository.ResultCallback<JSONObject>() {
            @Override
            public void onSuccess(JSONObject result) {
                if (destroyed) return;
                if (BulletinFactory.canShowBulletin(EveOfficialDocumentLibraryFragment.this)) {
                    BulletinFactory.of(EveOfficialDocumentLibraryFragment.this).createSimpleBulletin(
                            org.telegram.messenger.R.raw.contact_check,
                            "Update " + decision + "d.").show();
                }
                loadUpdates();
            }

            @Override
            public void onError(String message, int httpStatus) {
                if (!destroyed && BulletinFactory.canShowBulletin(EveOfficialDocumentLibraryFragment.this)) {
                    BulletinFactory.of(EveOfficialDocumentLibraryFragment.this).createErrorBulletin(
                            !TextUtils.isEmpty(message) ? message : "Action failed.").show();
                }
            }
        };
        repo.runWithAdminToken(cb, token -> {
            JSONObject res = repo.exams.decidePendingSyllabusUpdate(token, updateId, decision, examId);
            repo.postSuccess(cb, res);
        });
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        super.onFragmentDestroy();
    }

    private int dp(float v) {
        return AndroidUtilities.dp(v);
    }
}
