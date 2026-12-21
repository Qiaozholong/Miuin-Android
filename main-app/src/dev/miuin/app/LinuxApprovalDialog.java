package dev.miuin.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Native programmatic modal approval dialog for single-use Linux command execution.
 *
 * <p>Security &amp; UX guarantees:
 * <ul>
 *   <li>Zero AndroidX, zero {@code R.*} references, zero {@code android.util.Log}, zero extra
 *       Android permissions.</li>
 *   <li>Displays the full, exact, unmodified command in a scrollable monospace block without
 *       truncation or ellipsizing, pinned above always-reachable action buttons
 *       ({@code 拒绝} / {@code 仅本次执行}).</li>
 *   <li>Clearly warns that commands execute in {@code /workspace} under the same Android UID and
 *       SELinux sandbox as the app (not a kernel-isolated container), with 60s timeout and no
 *       auto-approve or retry.</li>
 *   <li>Defends against overlay taps (tapjacking) via {@code setFilterTouchesWhenObscured(true)}
 *       and explicit {@link MotionEvent#FLAG_WINDOW_IS_OBSCURED} /
 *       {@link MotionEvent#FLAG_WINDOW_IS_PARTIALLY_OBSCURED} filtering plus dialog focus checks
 *       before approving.</li>
 *   <li>Fails closed on Back/cancel/dismiss; outside touches are disabled so accidental taps
 *       cannot interact with or dismiss the prompt unexpectedly.</li>
 * </ul>
 */
final class LinuxApprovalDialog implements LinuxApprovalController.DialogHandle {

    static final String BUTTON_REJECT_TEXT = "拒绝";
    static final String BUTTON_APPROVE_TEXT = "仅本次执行";

    // Value of MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED (API 29+)
    static final int FLAG_WINDOW_IS_PARTIALLY_OBSCURED_COMPAT = 0x2;

    private static final int COLOR_CARD = 0xFF18223C;
    private static final int COLOR_CARD_BORDER = 0xFF334674;
    private static final int COLOR_WARN_BG = 0xFF332818;
    private static final int COLOR_WARN_BORDER = 0xFF7D6230;
    private static final int COLOR_WARN_TEXT = 0xFFFFD89B;
    private static final int COLOR_CMD_BG = 0xFF09101E;
    private static final int COLOR_CMD_BORDER = 0xFF2B3B63;
    private static final int COLOR_BADGE_BG = 0xFF26315D;
    private static final int COLOR_BADGE_TEXT = 0xFFE6EAFF;

    private static final int COLOR_TEXT_PRIMARY = 0xFFF1F7FF;
    private static final int COLOR_TEXT_SECONDARY = 0xFFAFC2DD;
    private static final int COLOR_TEXT_TERMINAL = 0xFFDCE9FF;

    private static final int COLOR_REJECT_BG = 0xFF3B1E2B;
    private static final int COLOR_REJECT_BORDER = 0xFF8C3E53;
    private static final int COLOR_REJECT_TEXT = 0xFFFFB4C4;

    private static final int COLOR_APPROVE_BG = 0xFF123633;
    private static final int COLOR_APPROVE_BORDER = 0xFF338778;
    private static final int COLOR_APPROVE_TEXT = 0xFF73F0D2;

    private static final int COLOR_DANGER_ALERT = 0xFFFF8EA8;

    private final Dialog dialog;
    private boolean decided = false;

    private LinuxApprovalDialog(Dialog dialog) {
        this.dialog = dialog;
    }

    /**
     * Pure helper checking whether a {@link MotionEvent} flags bitmask indicates a full or
     * partial overlay obscuring the window (API 26–35 compatible).
     */
    static boolean isTouchObscured(int motionEventFlags, int sdkInt) {
        if ((motionEventFlags & MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0) {
            return true;
        }
        if (sdkInt >= 29 && (motionEventFlags & FLAG_WINDOW_IS_PARTIALLY_OBSCURED_COMPAT) != 0) {
            return true;
        }
        return false;
    }

    static LinuxApprovalDialog show(
            final Activity activity,
            final String exactCommand,
            final int utf8Bytes,
            final Runnable onApprove,
            final Runnable onReject,
            final Runnable onCancel
    ) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);

        final LinuxApprovalDialog handle = new LinuxApprovalDialog(dialog);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedDrawable(COLOR_CARD, COLOR_CARD_BORDER, dp(activity, 1), dp(activity, 16)));
        int pad = dp(activity, 16);
        card.setPadding(pad, pad, pad, pad);
        card.setFilterTouchesWhenObscured(true);

        // Header row
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = new TextView(activity);
        titleView.setText("确认执行 Linux 命令");
        titleView.setTextColor(COLOR_TEXT_PRIMARY);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headerRow.addView(titleView, titleLp);

        TextView badgeView = new TextView(activity);
        badgeView.setText("单次审批");
        badgeView.setTextColor(COLOR_BADGE_TEXT);
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        badgeView.setTypeface(Typeface.DEFAULT_BOLD);
        badgeView.setPadding(dp(activity, 8), dp(activity, 3), dp(activity, 8), dp(activity, 3));
        badgeView.setBackground(makeRoundedDrawable(COLOR_BADGE_BG, COLOR_CARD_BORDER, dp(activity, 1), dp(activity, 10)));
        headerRow.addView(badgeView);

        card.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Scrollable middle area containing warning + full exact monospace command
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int dialogWidth = Math.min(dp(activity, 520), (int) (dm.widthPixels * 0.92f));
        int maxDialogHeight = (int) (dm.heightPixels * 0.84f);
        int maxScrollHeight = Math.min(
                dp(activity, 320),
                Math.max(dp(activity, 120), maxDialogHeight - dp(activity, 160))
        );

        MaxHeightScrollView scrollView = new MaxHeightScrollView(activity, maxScrollHeight);
        scrollView.setFillViewport(false);
        scrollView.setVerticalScrollBarEnabled(true);
        scrollView.setFilterTouchesWhenObscured(true);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollLp.topMargin = dp(activity, 12);
        scrollLp.bottomMargin = dp(activity, 12);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setFilterTouchesWhenObscured(true);

        // Security warning block (/workspace + same UID warning)
        TextView warningView = new TextView(activity);
        warningView.setText(
                "工作目录：/workspace（保存在 Miuin Runtime 中）\n"
                + "命令由离线的 Miuin Runtime 执行。它与主应用使用不同的 Android UID。"
                + "命令可以读写工作区，也可能访问 Runtime 的其他私有数据。\n"
                + "仅批准本次执行。最长运行 60 秒，输出上限 8 KiB，不自动重试。"
        );
        warningView.setTextColor(COLOR_WARN_TEXT);
        warningView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        warningView.setLineSpacing(dp(activity, 2), 1.0f);
        int warnPad = dp(activity, 10);
        warningView.setPadding(warnPad, warnPad, warnPad, warnPad);
        warningView.setBackground(makeRoundedDrawable(
                COLOR_WARN_BG, COLOR_WARN_BORDER, dp(activity, 1), dp(activity, 10)));
        body.addView(warningView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Exact command label
        TextView cmdLabel = new TextView(activity);
        cmdLabel.setText("完整命令（逐字执行，共 " + utf8Bytes + " / "
                + LinuxApprovalPolicy.MAX_COMMAND_UTF8_BYTES + " 字节 UTF-8）：");
        cmdLabel.setTextColor(COLOR_TEXT_SECONDARY);
        cmdLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = dp(activity, 12);
        labelLp.bottomMargin = dp(activity, 6);
        body.addView(cmdLabel, labelLp);

        // Full exact monospace command text (never truncated, never ellipsized)
        TextView commandView = new TextView(activity);
        commandView.setText(exactCommand);
        commandView.setTypeface(Typeface.MONOSPACE);
        commandView.setTextColor(COLOR_TEXT_TERMINAL);
        commandView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        commandView.setHorizontallyScrolling(false);
        commandView.setTextDirection(View.TEXT_DIRECTION_LTR);
        commandView.setTextIsSelectable(true);
        commandView.setLineSpacing(dp(activity, 2), 1.0f);
        int cmdPad = dp(activity, 10);
        commandView.setPadding(cmdPad, cmdPad, cmdPad, cmdPad);
        commandView.setBackground(makeRoundedDrawable(
                COLOR_CMD_BG, COLOR_CMD_BORDER, dp(activity, 1), dp(activity, 10)));
        commandView.setFilterTouchesWhenObscured(true);
        body.addView(commandView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scrollView.addView(body, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scrollView, scrollLp);

        // Inline overlay tapjacking warning (hidden until an obscured touch is blocked)
        final TextView overlayAlertView = new TextView(activity);
        overlayAlertView.setText("检测到悬浮窗遮挡，已阻止本次点击。请关闭遮挡窗口后再操作。");
        overlayAlertView.setTextColor(COLOR_DANGER_ALERT);
        overlayAlertView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        overlayAlertView.setVisibility(View.GONE);
        LinearLayout.LayoutParams alertLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alertLp.bottomMargin = dp(activity, 8);
        card.addView(overlayAlertView, alertLp);

        // Fixed bottom action buttons: 拒绝 & 仅本次执行
        LinearLayout buttonRow = new LinearLayout(activity);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER_VERTICAL);
        buttonRow.setFilterTouchesWhenObscured(true);

        Button rejectBtn = createActionButton(
                activity,
                BUTTON_REJECT_TEXT,
                COLOR_REJECT_BG,
                COLOR_REJECT_BORDER,
                COLOR_REJECT_TEXT
        );
        LinearLayout.LayoutParams rejectLp = new LinearLayout.LayoutParams(
                0, dp(activity, 44), 1f);
        rejectLp.rightMargin = dp(activity, 8);
        buttonRow.addView(rejectBtn, rejectLp);

        Button approveBtn = createActionButton(
                activity,
                BUTTON_APPROVE_TEXT,
                COLOR_APPROVE_BG,
                COLOR_APPROVE_BORDER,
                COLOR_APPROVE_TEXT
        );
        LinearLayout.LayoutParams approveLp = new LinearLayout.LayoutParams(
                0, dp(activity, 44), 1f);
        approveLp.leftMargin = dp(activity, 8);
        buttonRow.addView(approveBtn, approveLp);

        card.addView(buttonRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Block full and partial overlay taps on both buttons and card container.
        View.OnTouchListener obscureBlocker = new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event != null && isTouchObscured(event.getFlags(), Build.VERSION.SDK_INT)) {
                    overlayAlertView.setVisibility(View.VISIBLE);
                    return true;
                }
                return false;
            }
        };
        card.setOnTouchListener(obscureBlocker);
        rejectBtn.setOnTouchListener(obscureBlocker);
        approveBtn.setOnTouchListener(obscureBlocker);

        rejectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handle.decided) {
                    return;
                }
                handle.decided = true;
                if (onReject != null) {
                    onReject.run();
                }
            }
        });

        approveBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handle.decided) {
                    return;
                }
                if (activity.isFinishing() || activity.isDestroyed() || !dialog.isShowing()) {
                    return;
                }
                Window w = dialog.getWindow();
                View decor = w != null ? w.getDecorView() : null;
                if (decor != null && !decor.hasWindowFocus()) {
                    overlayAlertView.setVisibility(View.VISIBLE);
                    return;
                }
                handle.decided = true;
                if (onApprove != null) {
                    onApprove.run();
                }
            }
        });

        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                if (!handle.decided) {
                    handle.decided = true;
                    if (onCancel != null) {
                        onCancel.run();
                    }
                }
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (!handle.decided) {
                    handle.decided = true;
                    if (onCancel != null) {
                        onCancel.run();
                    }
                }
            }
        });

        dialog.setContentView(card);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = dialogWidth;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
            // Keep the parent-specific layout params assigned by Dialog.setContentView.
            View decor = window.getDecorView();
            if (decor != null) {
                decor.setFilterTouchesWhenObscured(true);
            }
        }

        try {
            dialog.show();
        } catch (Throwable ignored) {
            handle.decided = true;
            return null;
        }
        return handle;
    }

    private static final class MaxHeightScrollView extends ScrollView {
        private final int maxHeightPx;

        MaxHeightScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int boundedHeightSpec = View.MeasureSpec.makeMeasureSpec(
                    maxHeightPx, View.MeasureSpec.AT_MOST);
            super.onMeasure(widthMeasureSpec, boundedHeightSpec);
        }
    }

    @Override
    public void dismiss() {
        decided = true;
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (Throwable ignored) {
        }
    }

    private static Button createActionButton(
            Context context,
            String text,
            int bgColor,
            int borderColor,
            int textColor
    ) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setBackground(makeRoundedDrawable(bgColor, borderColor, dp(context, 1), dp(context, 10)));
        btn.setFilterTouchesWhenObscured(true);
        btn.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
        return btn;
    }

    private static GradientDrawable makeRoundedDrawable(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setStroke(strokePx, strokeColor);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                context.getResources().getDisplayMetrics()
        ));
    }
}
