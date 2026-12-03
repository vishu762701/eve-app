package org.telegram.ui.eve.admin;

import android.app.Activity;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Student search, Premium/UPI pricing, transactions, admin roles, audit log, and generation job dialogs.
 */
public final class EveAdminOperationsDialogs {

    private EveAdminOperationsDialogs() {
    }

    public static void showStudentSearchDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        LinearLayout container = EveAdminDialogUi.makeFormContainer(activity);
        EditText queryInput = EveAdminDialogUi.addField(activity, container, "Search by name, @username, phone, or email (blank = latest)", "", InputType.TYPE_CLASS_TEXT, rp);
        AlertDialog dialog = new AlertDialog.Builder(activity, rp)
                .setTitle("Student Management")
                .setView(EveAdminDialogUi.wrapScroll(activity, container))
                .setPositiveButton("Search", (d, w) -> loadStudents(fragment, repo, EveAdminDialogUi.text(queryInput), onMutated))
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        dialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(queryInput));
        fragment.showDialog(dialog);
    }

    private static void loadStudents(BaseFragment fragment, EveAdminRepository repo, String query, Runnable onMutated) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminStudentItem>> cb = EveAdminDialogUi.callback(fragment, students -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            if (students.isEmpty()) {
                EveAdminDialogUi.showInfo(fragment, "No students matched query.");
                return;
            }
            String[] labels = new String[students.size()];
            for (int i = 0; i < students.size(); i++) {
                EveAdminModels.AdminStudentItem s = students.get(i);
                labels[i] = s.displayName + " (" + s.email + ")" + (s.disabled ? " [DISABLED]" : "");
            }
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "Students (" + students.size() + ")",
                    labels,
                    EveAdminDialogUi.uniformIcons(labels.length, R.drawable.settings_account),
                    which -> showStudentActionSheet(fragment, repo, students.get(which), onMutated));
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.searchStudents(token, query, 1, 30)));
    }

    private static void showStudentActionSheet(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminStudentItem student,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        CharSequence[] actions = new CharSequence[] {
                "View Attempt History",
                student.disabled ? "Enable Student Account" : "Disable / Suspend Student Account",
                "Grant EVE Premium (30 Days)",
                "Revoke EVE Premium"
        };
        int[] icons = new int[] {
                R.drawable.msg_recent,
                student.disabled ? R.drawable.msg_select : R.drawable.msg_block,
                R.drawable.settings_premium,
                R.drawable.msg_delete
        };
        boolean[] destructive = new boolean[] { false, !student.disabled, false, true };
        String identitySuffix = !student.username.isEmpty()
                ? ("@" + student.username)
                : (!student.phone.isEmpty() ? student.phone : student.email);
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                !TextUtils.isEmpty(identitySuffix) ? (student.displayName + " (" + identitySuffix + ")") : student.displayName,
                actions,
                icons,
                destructive,
                which -> {
                    if (which == 0) {
                        EveAdminRepository.ResultCallback<List<EveAdminModels.StudentAttemptItem>> acb = EveAdminDialogUi.callback(fragment, attempts -> {
                            StringBuilder sb = new StringBuilder();
                            if (attempts.isEmpty()) {
                                sb.append("No recorded test attempts.");
                            } else {
                                for (EveAdminModels.StudentAttemptItem a : attempts) {
                                    sb.append("• ").append(EveAnimatedEmojiHelper.stripMarkupToPlainText(a.examName)).append(": ")
                                            .append(String.format(Locale.US, "%.1f", a.score)).append("/").append(a.total)
                                            .append(" (").append(a.correct).append(" right, ").append(a.wrong).append(" wrong)\n");
                                }
                            }
                            EveAdminDialogUi.showTextDialog(fragment, student.displayName + " Attempts", sb.toString().trim());
                        });
                        repo.runWithAdminToken(acb, token -> repo.postSuccess(acb, repo.fetchStudentAttempts(token, student.id)));
                    } else if (which == 1) {
                        EveAdminRepository.ResultCallback<String> scb = EveAdminDialogUi.callback(fragment, msg -> {
                            EveAdminDialogUi.showInfo(fragment, msg);
                            if (onMutated != null) onMutated.run();
                        });
                        repo.runWithAdminToken(scb, token -> {
                            boolean nextDisabled = !student.disabled;
                            repo.setStudentDisabled(token, student.id, nextDisabled);
                            repo.postSuccess(scb, nextDisabled ? "Student account disabled." : "Student account enabled.");
                        });
                    } else if (which == 2) {
                        EveAdminRepository.ResultCallback<String> gcb = EveAdminDialogUi.callback(fragment, msg -> {
                            EveAdminDialogUi.showInfo(fragment, msg);
                            if (onMutated != null) onMutated.run();
                        });
                        repo.runWithAdminToken(gcb, token -> {
                            repo.grantPremium(token, student.id, "EVE Premium", 30, false);
                            repo.postSuccess(gcb, "Granted 30 days EVE Premium.");
                        });
                    } else {
                        EveAdminRepository.ResultCallback<String> rcb = EveAdminDialogUi.callback(fragment, msg -> {
                            EveAdminDialogUi.showInfo(fragment, msg);
                            if (onMutated != null) onMutated.run();
                        });
                        repo.runWithAdminToken(rcb, token -> {
                            repo.revokePremium(token, student.id);
                            repo.postSuccess(rcb, "Premium access revoked.");
                        });
                    }
                });
    }

    public static void showPricingAndUpiDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onSaved) {
        EveAdminRepository.ResultCallback<EveAdminModels.PremiumConfigModel> cb = EveAdminDialogUi.callback(fragment, cfg -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            Theme.ResourcesProvider rp = fragment.getResourceProvider();
            LinearLayout container = EveAdminDialogUi.makeFormContainer(activity);
            TextCheckCell enabledCheck = new TextCheckCell(activity, rp);
            enabledCheck.setTextAndCheck("Premium Subscriptions Enabled", cfg.isEnabled, true);
            enabledCheck.setOnClickListener(v -> enabledCheck.setChecked(!enabledCheck.isChecked()));
            container.addView(enabledCheck);

            TextCheckCell lifetimeCheck = new TextCheckCell(activity, rp);
            lifetimeCheck.setTextAndCheck("Lifetime Plan", cfg.isLifetime, true);
            lifetimeCheck.setOnClickListener(v -> lifetimeCheck.setChecked(!lifetimeCheck.isChecked()));
            container.addView(lifetimeCheck);

            TextCheckCell upiCheck = new TextCheckCell(activity, rp);
            upiCheck.setTextAndCheck("UPI Payments Enabled", cfg.upiEnabled, true);
            upiCheck.setOnClickListener(v -> upiCheck.setChecked(!upiCheck.isChecked()));
            container.addView(upiCheck);

            TextCheckCell qrCheck = new TextCheckCell(activity, rp);
            qrCheck.setTextAndCheck("QR Code Checkout Enabled", cfg.qrEnabled, false);
            qrCheck.setOnClickListener(v -> qrCheck.setChecked(!qrCheck.isChecked()));
            container.addView(qrCheck);

            EditText planInput = EveAdminDialogUi.addField(activity, container, "Plan Name", cfg.planName, InputType.TYPE_CLASS_TEXT, rp);
            EditText priceInput = EveAdminDialogUi.addField(activity, container, "Price (INR 1-1000000)", String.valueOf(cfg.priceInr), InputType.TYPE_CLASS_NUMBER, rp);
            EditText daysInput = EveAdminDialogUi.addField(activity, container, "Duration Days (1-3650)", String.valueOf(cfg.durationDays), InputType.TYPE_CLASS_NUMBER, rp);
            EditText vpaInput = EveAdminDialogUi.addField(activity, container, "Merchant UPI VPA", cfg.merchantVpa, InputType.TYPE_CLASS_TEXT, rp);
            EditText merchantInput = EveAdminDialogUi.addField(activity, container, "Merchant Display Name", cfg.merchantName, InputType.TYPE_CLASS_TEXT, rp);
            EditText expiryInput = EveAdminDialogUi.addField(activity, container, "Payment Session Expiry (minutes)", String.valueOf(cfg.sessionExpiryMinutes), InputType.TYPE_CLASS_NUMBER, rp);
            EditText descInput = EveAdminDialogUi.addField(activity, container, "Plan Description", cfg.description, InputType.TYPE_CLASS_TEXT, rp);

            TextSettingsCell previewQrCell = new TextSettingsCell(activity, rp);
            previewQrCell.setText("Preview Payment QR", false);
            previewQrCell.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText, rp));
            previewQrCell.setBackground(Theme.getSelectorDrawable(false));
            previewQrCell.setOnClickListener(v -> {
                String vpa = EveAdminDialogUi.textOr(vpaInput, cfg.merchantVpa).trim();
                String merchant = EveAdminDialogUi.textOr(merchantInput, cfg.merchantName).trim();
                int amount = EveAdminDialogUi.parseIntBounded(priceInput, cfg.priceInr, 1, 1_000_000);
                String plan = EveAdminDialogUi.textOr(planInput, "EVE Premium").trim();
                if (vpa.isEmpty()) {
                    EveAdminDialogUi.showInfo(fragment, "Enter a Merchant UPI VPA first to preview the payment QR code.");
                    return;
                }
                String uri = "upi://pay?pa=" + Uri.encode(vpa)
                        + "&pn=" + Uri.encode(merchant.isEmpty() ? "EVE" : merchant)
                        + "&am=" + amount
                        + "&cu=INR"
                        + "&tn=" + Uri.encode(plan);
                org.telegram.ui.eve.premium.EvePremiumQrSheet.showAdminPreview(fragment, uri, vpa, plan, amount);
            });
            container.addView(previewQrCell);

            AlertDialog configDialog = new AlertDialog.Builder(activity, rp)
                    .setTitle("Pricing, Plans & UPI / QR Settings")
                    .setView(EveAdminDialogUi.wrapScroll(activity, container))
                    .setPositiveButton("Save Config", (d, w) -> {
                        EveAdminModels.PremiumConfigModel updated = new EveAdminModels.PremiumConfigModel(
                                enabledCheck.isChecked(),
                                EveAdminDialogUi.textOr(planInput, "EVE Premium"),
                                EveAdminDialogUi.parseIntBounded(priceInput, cfg.priceInr, 1, 1_000_000),
                                "INR",
                                EveAdminDialogUi.parseIntBounded(daysInput, cfg.durationDays, 1, 3650),
                                lifetimeCheck.isChecked(),
                                EveAdminDialogUi.textOr(descInput, "Unlock eligible EVE tests"),
                                cfg.benefits,
                                qrCheck.isChecked(),
                                upiCheck.isChecked(),
                                EveAdminDialogUi.parseIntBounded(expiryInput, cfg.sessionExpiryMinutes, 1, 1440),
                                EveAdminDialogUi.textOr(vpaInput, cfg.merchantVpa),
                                EveAdminDialogUi.textOr(merchantInput, cfg.merchantName)
                        );
                        EveAdminRepository.ResultCallback<String> saveCb = EveAdminDialogUi.callback(fragment, msg -> {
                            EveAdminDialogUi.showInfo(fragment, msg);
                            if (onSaved != null) onSaved.run();
                        });
                        repo.runWithAdminToken(saveCb, token -> {
                            repo.updatePremiumConfig(token, updated);
                            repo.postSuccess(saveCb, "Pricing & UPI/QR configuration saved.");
                        });
                    })
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create();
            configDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(planInput));
            fragment.showDialog(configDialog);
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchPremiumConfig(token)));
    }

    public static void showTransactionsDialog(BaseFragment fragment, EveAdminRepository repo) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        CharSequence[] statuses = new CharSequence[] { "ALL", "PAID", "PENDING", "FAILED", "EXPIRED", "REFUNDED" };
        int[] statusIcons = new int[] {
                R.drawable.msg_list, R.drawable.msg_select, R.drawable.msg_recent,
                R.drawable.msg_warning, R.drawable.msg_block, R.drawable.msg_retry
        };
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                "Filter Payment Orders",
                statuses,
                statusIcons,
                which -> {
                    String filter = which == 0 ? "" : statuses[which].toString();
                    EveAdminRepository.ResultCallback<List<EveAdminModels.PaymentTransactionItem>> cb = EveAdminDialogUi.callback(fragment, txs -> {
                        StringBuilder sb = new StringBuilder();
                        if (txs.isEmpty()) {
                            sb.append("No payment orders recorded for this filter.");
                        } else {
                            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
                            for (int i = 0; i < Math.min(txs.size(), 40); i++) {
                                EveAdminModels.PaymentTransactionItem tx = txs.get(i);
                                sb.append("• ").append(tx.planName).append(" — ₹").append(tx.amount)
                                        .append(" [").append(tx.status).append("]\n  ")
                                        .append(tx.orderId).append(" • ").append(tx.userEmail).append("\n  ")
                                        .append(tx.paymentMethod).append(" • ")
                                        .append(tx.createdAt > 0 ? fmt.format(new Date(tx.createdAt)) : "-")
                                        .append("\n");
                            }
                        }
                        EveAdminDialogUi.showTextDialog(fragment, "Payment Transactions (" + txs.size() + ")", sb.toString().trim());
                    });
                    repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchTransactions(token, 50, filter)));
                });
    }

    public static void showAdminsManager(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.AdminMemberItem>> cb = EveAdminDialogUi.callback(fragment, admins -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            CharSequence[] labels = new CharSequence[admins.size() + 1];
            labels[0] = "+ Add Administrator";
            for (int i = 0; i < admins.size(); i++) {
                EveAdminModels.AdminMemberItem m = admins.get(i);
                labels[i + 1] = m.email + " — " + m.customTitle + " (" + m.rights.size() + " rights)";
            }
            int[] adminIcons = EveAdminDialogUi.uniformIcons(labels.length, R.drawable.settings_privacy);
            adminIcons[0] = R.drawable.msg_add;
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "Admin Roles & Permissions",
                    labels,
                    adminIcons,
                    which -> {
                        if (which == 0) {
                            showAddOrEditAdminDialog(fragment, repo, null, onMutated);
                        } else {
                            EveAdminModels.AdminMemberItem member = admins.get(which - 1);
                            if (member.isOwner) {
                                EveAdminDialogUi.showTextDialog(fragment, member.email, "Built-in Owner — all " + EveAdminModels.ALL_RIGHTS.length + " server permissions enforced.");
                            } else {
                                showAddOrEditAdminDialog(fragment, repo, member, onMutated);
                            }
                        }
                    });
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAdmins(token)));
    }

    private static void showAddOrEditAdminDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            EveAdminModels.AdminMemberItem existing,
            Runnable onMutated) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        Theme.ResourcesProvider rp = fragment.getResourceProvider();
        LinearLayout container = EveAdminDialogUi.makeFormContainer(activity);
        EditText emailInput = EveAdminDialogUi.addField(activity, container, "Admin Email", existing != null ? existing.email : "", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, rp);
        if (existing != null) {
            emailInput.setEnabled(false);
        }
        EditText titleInput = EveAdminDialogUi.addField(activity, container, "Custom Role Title", existing != null ? existing.customTitle : "Moderator", InputType.TYPE_CLASS_TEXT, rp);

        List<TextCheckCell> rightChecks = new ArrayList<>();
        Set<String> currentRights = existing != null ? existing.rights : new HashSet<>();
        for (int i = 0; i < EveAdminModels.ALL_RIGHTS.length; i++) {
            String right = EveAdminModels.ALL_RIGHTS[i];
            TextCheckCell check = new TextCheckCell(activity, rp);
            check.setTextAndCheck(EveAdminUiChrome.formatActionTitle(right), currentRights.contains(right), i < EveAdminModels.ALL_RIGHTS.length - 1 || existing != null);
            check.setOnClickListener(v -> check.setChecked(!check.isChecked()));
            rightChecks.add(check);
            container.addView(check);
        }

        final AlertDialog[] dialogHolder = new AlertDialog[1];
        if (existing != null) {
            TextSettingsCell removeCell = new TextSettingsCell(activity, rp);
            removeCell.setText("Remove Administrator", false);
            removeCell.setTextColor(Theme.getColor(Theme.key_text_RedRegular, rp));
            removeCell.setBackground(Theme.getSelectorDrawable(false));
            removeCell.setOnClickListener(v -> {
                if (dialogHolder[0] != null) {
                    dialogHolder[0].dismiss();
                }
                AlertDialog confirmRemove = new AlertDialog.Builder(activity, rp)
                        .setTitle("Remove Administrator?")
                        .setMessage("Revoke admin access from " + existing.email + "?")
                        .setPositiveButton("Remove", (dd, ww) -> {
                            EveAdminRepository.ResultCallback<String> rcb = EveAdminDialogUi.callback(fragment, msg -> {
                                EveAdminDialogUi.showInfo(fragment, msg);
                                if (onMutated != null) onMutated.run();
                            });
                            repo.runWithAdminToken(rcb, token -> {
                                repo.removeAdmin(token, existing.email);
                                repo.postSuccess(rcb, "Administrator removed.");
                            });
                        })
                        .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                        .makeRed(AlertDialog.BUTTON_POSITIVE)
                        .create();
                fragment.showDialog(confirmRemove);
            });
            container.addView(removeCell);
        }

        AlertDialog editDialog = new AlertDialog.Builder(activity, rp)
                .setTitle(existing == null ? "Add Administrator" : "Edit Rights: " + existing.email)
                .setView(EveAdminDialogUi.wrapScroll(activity, container))
                .setPositiveButton("Save", (d, w) -> {
                    String email = EveAdminDialogUi.text(emailInput).toLowerCase(Locale.US);
                    String title = EveAdminDialogUi.textOr(titleInput, "Admin");
                    if (email.isEmpty() || !email.contains("@")) {
                        EveAdminDialogUi.showError(fragment, "Enter a valid administrator email.");
                        return;
                    }
                    List<String> selected = new ArrayList<>();
                    for (int i = 0; i < rightChecks.size(); i++) {
                        if (rightChecks.get(i).isChecked()) {
                            selected.add(EveAdminModels.ALL_RIGHTS[i]);
                        }
                    }
                    EveAdminRepository.ResultCallback<String> scb = EveAdminDialogUi.callback(fragment, msg -> {
                        EveAdminDialogUi.showInfo(fragment, msg);
                        if (onMutated != null) onMutated.run();
                    });
                    repo.runWithAdminToken(scb, token -> {
                        if (existing == null) {
                            repo.addAdmin(token, email, selected, title);
                            repo.postSuccess(scb, "Admin added with " + selected.size() + " permissions.");
                        } else {
                            repo.updateAdminRights(token, existing.email, selected, title);
                            repo.postSuccess(scb, "Admin rights updated.");
                        }
                    });
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        dialogHolder[0] = editDialog;
        editDialog.setOnDismissListener(d -> AndroidUtilities.hideKeyboard(titleInput));
        fragment.showDialog(editDialog);
    }

    public static void showAuditLogDialog(BaseFragment fragment, EveAdminRepository repo) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.AuditLogEntry>> cb = EveAdminDialogUi.callback(fragment, entries -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            StringBuilder sb = new StringBuilder();
            if (entries.isEmpty()) {
                sb.append("No audit records yet.");
            } else {
                SimpleDateFormat fmt = new SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US);
                for (EveAdminModels.AuditLogEntry e : entries) {
                    String title = EveAdminUiChrome.formatActionTitle(e.actionType);
                    sb.append("• ").append(title);
                    if (!e.description.isEmpty()) {
                        sb.append("\n  ").append(e.description);
                    }
                    sb.append("\n  ").append(e.adminEmail.isEmpty() ? "Admin" : e.adminEmail)
                            .append(" • ")
                            .append(e.timestamp > 0 ? fmt.format(new Date(e.timestamp)) : "-")
                            .append("\n\n");
                }
            }
            EveAdminDialogUi.showTextDialog(fragment, "Audit Log (" + entries.size() + ")", sb.toString().trim());
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchAuditLogs(token, 50)));
    }

    public static void showPremiumUsersDialog(BaseFragment fragment, EveAdminRepository repo, Runnable onMutated) {
        EveAdminRepository.ResultCallback<List<EveAdminModels.PremiumUserItem>> cb = EveAdminDialogUi.callback(fragment, users -> {
            Activity activity = fragment.getParentActivity();
            if (activity == null) return;
            String[] labels = new String[users.size() + 1];
            labels[0] = "+ Grant / Manage by Student Search";
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            for (int i = 0; i < users.size(); i++) {
                EveAdminModels.PremiumUserItem u = users.get(i);
                String exp = u.expiresAt > 0 ? fmt.format(new Date(u.expiresAt)) : "Lifetime";
                labels[i + 1] = u.displayName + " (" + u.email + ") • " + u.planName + " • " + exp;
            }
            int[] icons = EveAdminDialogUi.uniformIcons(labels.length, R.drawable.settings_premium);
            icons[0] = R.drawable.msg_search;
            EveAdminDialogUi.showIconActionSheet(
                    fragment,
                    "EVE Premium Subscribers (" + users.size() + ")",
                    labels,
                    icons,
                    idx -> {
                        if (idx == 0) {
                            EveAdminUiChrome.safePresentFragment(fragment, new EveAdminStudentsFragment());
                        } else {
                            EveAdminModels.PremiumUserItem u = users.get(idx - 1);
                            EveAdminDialogUi.showIconActionSheet(
                                    fragment,
                                    u.email,
                                    new CharSequence[] { "Extend +30 Days", "Revoke Premium" },
                                    new int[] { R.drawable.msg_add, R.drawable.msg_delete },
                                    new boolean[] { false, true },
                                    actIdx -> {
                                        EveAdminRepository.ResultCallback<String> rcb = EveAdminDialogUi.callback(fragment, msg -> {
                                            EveAdminDialogUi.showInfo(fragment, msg);
                                            if (onMutated != null) onMutated.run();
                                        });
                                        repo.runWithAdminToken(rcb, token -> {
                                            if (actIdx == 0) {
                                                repo.extendPremium(token, u.userId, 30);
                                                repo.postSuccess(rcb, "Extended +30 days.");
                                            } else {
                                                repo.revokePremium(token, u.userId);
                                                repo.postSuccess(rcb, "Premium revoked.");
                                            }
                                        });
                                    });
                        }
                    });
        });
        repo.runWithAdminToken(cb, token -> repo.postSuccess(cb, repo.fetchPremiumUsers(token)));
    }

    public static void showGenerationJobsDialog(
            BaseFragment fragment,
            EveAdminRepository repo,
            List<EveAdminModels.GenerationJobItem> generationJobs,
            Runnable onRetried) {
        Activity act = fragment.getParentActivity();
        if (act == null) return;
        if (generationJobs == null || generationJobs.isEmpty()) {
            BulletinFactory.of(fragment).createSimpleBulletin(R.raw.info, "No recent generation jobs.").show();
            return;
        }
        CharSequence[] labels = new CharSequence[generationJobs.size()];
        int[] icons = new int[generationJobs.size()];
        for (int i = 0; i < generationJobs.size(); i++) {
            EveAdminModels.GenerationJobItem j = generationJobs.get(i);
            labels[i] = "[" + j.status + "] " + j.examId + (j.retryable ? " (Tap to Retry)" : "");
            icons[i] = j.retryable ? R.drawable.msg_retry : R.drawable.msg_info;
        }
        EveAdminDialogUi.showIconActionSheet(
                fragment,
                "Generation Jobs",
                labels,
                icons,
                idx -> {
                    EveAdminModels.GenerationJobItem j = generationJobs.get(idx);
                    if (!j.retryable) {
                        EveAdminDialogUi.showTextDialog(fragment, "Job " + j.id, "Status: " + j.status + "\nCategory: " + j.errorCategory);
                        return;
                    }
                    EveAdminRepository.ResultCallback<Void> cb = EveAdminDialogUi.callback(fragment, ignored -> {
                        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.contact_check, "Job retried.").show();
                        if (onRetried != null) onRetried.run();
                    });
                    repo.runWithAdminToken(cb, token -> {
                        repo.retryGenerationJob(token, j.id);
                        repo.postSuccess(cb, null);
                    });
                });
    }
}
