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
 * Native programmatic approval dialog driven purely by {@link ToolApprovalPresenter} content.
 * Renders title/badge, disclosed warnings, bounded scrollable sections (including edit old/new
 * previews and exact shell/Python text), and the presenter's buttons (once / session /
 * permanent / reject or always-confirm single action). Defends against overlay tapjacking and
 * fails closed on Back/dismiss. No new Activity, no AndroidX, no logging.
 */
final class ToolApprovalDialog implements ToolRequestController.DialogHandle {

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
    private static final int COLOR_SECONDARY_BG = 0xFF1B2748;
    private static final int COLOR_SECONDARY_BORDER = 0xFF3C4F84;
    private static final int COLOR_DANGER_ALERT = 0xFFFF8EA8;

    private final Dialog dialog;
    private boolean decided = false;

    private ToolApprovalDialog(Dialog dialog) {
        this.dialog = dialog;
    }

    static ToolApprovalDialog show(
            final Activity activity,
            final ToolApprovalPresenter.ApprovalContent content,
            final Runnable onOnce,
            final Runnable onSession,
            final Runnable onPermanent,
            final Runnable onReject,
            final Runnable onCancel) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || content == null) {
            return null;
        }

        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);

        final ToolApprovalDialog handle = new ToolApprovalDialog(dialog);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedDrawable(COLOR_CARD, COLOR_CARD_BORDER,
                dp(activity, 1), dp(activity, 16)));
        int pad = dp(activity, 16);
        card.setPadding(pad, pad, pad, pad);
        card.setFilterTouchesWhenObscured(true);

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = new TextView(activity);
        titleView.setText(content.title);
        titleView.setTextColor(COLOR_TEXT_PRIMARY);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headerRow.addView(titleView, titleLp);

        TextView badgeView = new TextView(activity);
        badgeView.setText(content.badge);
        badgeView.setTextColor(COLOR_BADGE_TEXT);
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        badgeView.setTypeface(Typeface.DEFAULT_BOLD);
        badgeView.setPadding(dp(activity, 8), dp(activity, 3), dp(activity, 8), dp(activity, 3));
        badgeView.setBackground(makeRoundedDrawable(COLOR_BADGE_BG, COLOR_CARD_BORDER,
                dp(activity, 1), dp(activity, 10)));
        headerRow.addView(badgeView);

        card.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int dialogWidth = Math.min(dp(activity, 520), (int) (dm.widthPixels * 0.92f));
        int maxDialogHeight = (int) (dm.heightPixels * 0.84f);
        int buttonsHeight = dp(activity, 52) * Math.max(1, content.buttons.size())
                + dp(activity, 16) * Math.max(0, content.buttons.size() - 1);
        int maxScrollHeight = Math.min(
                dp(activity, 340),
                Math.max(dp(activity, 120), maxDialogHeight - buttonsHeight - dp(activity, 130)));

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

        if (!content.warnings.isEmpty()) {
            StringBuilder warnText = new StringBuilder();
            for (int i = 0; i < content.warnings.size(); i++) {
                if (i > 0) {
                    warnText.append("\n\n");
                }
                warnText.append(content.warnings.get(i));
            }
            TextView warningView = new TextView(activity);
            warningView.setText(warnText.toString());
            warningView.setTextColor(COLOR_WARN_TEXT);
            warningView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            warningView.setLineSpacing(dp(activity, 2), 1.0f);
            int warnPad = dp(activity, 10);
            warningView.setPadding(warnPad, warnPad, warnPad, warnPad);
            warningView.setBackground(makeRoundedDrawable(
                    COLOR_WARN_BG, COLOR_WARN_BORDER, dp(activity, 1), dp(activity, 10)));
            warningView.setFilterTouchesWhenObscured(true);
            body.addView(warningView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        for (int i = 0; i < content.sections.size(); i++) {
            ToolApprovalPresenter.Section section = content.sections.get(i);
            TextView label = new TextView(activity);
            label.setText(section.label);
            label.setTextColor(COLOR_TEXT_SECONDARY);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            labelLp.topMargin = dp(activity, 12);
            labelLp.bottomMargin = dp(activity, 6);
            body.addView(label, labelLp);

            TextView textView = new TextView(activity);
            textView.setText(section.text);
            if (section.monospace) {
                textView.setTypeface(Typeface.MONOSPACE);
                textView.setTextColor(COLOR_TEXT_TERMINAL);
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                textView.setTextDirection(View.TEXT_DIRECTION_LTR);
                textView.setTextIsSelectable(true);
                textView.setLineSpacing(dp(activity, 2), 1.0f);
                int cmdPad = dp(activity, 10);
                textView.setPadding(cmdPad, cmdPad, cmdPad, cmdPad);
                textView.setBackground(makeRoundedDrawable(
                        COLOR_CMD_BG, COLOR_CMD_BORDER, dp(activity, 1), dp(activity, 10)));
            } else {
                textView.setTextColor(COLOR_TEXT_PRIMARY);
                textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                textView.setLineSpacing(dp(activity, 2), 1.0f);
            }
            textView.setHorizontallyScrolling(false);
            textView.setFilterTouchesWhenObscured(true);
            body.addView(textView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        scrollView.addView(body, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scrollView, scrollLp);

        final TextView overlayAlertView = new TextView(activity);
        overlayAlertView.setText("检测到悬浮窗遮挡，已阻止本次点击。请关闭遮挡窗口后再操作。");
        overlayAlertView.setTextColor(COLOR_DANGER_ALERT);
        overlayAlertView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        overlayAlertView.setVisibility(View.GONE);
        LinearLayout.LayoutParams alertLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alertLp.bottomMargin = dp(activity, 8);
        card.addView(overlayAlertView, alertLp);

        View.OnTouchListener obscureBlocker = new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event != null
                        && LinuxApprovalDialog.isTouchObscured(
                        event.getFlags(), Build.VERSION.SDK_INT)) {
                    overlayAlertView.setVisibility(View.VISIBLE);
                    return true;
                }
                return false;
            }
        };
        card.setOnTouchListener(obscureBlocker);

        LinearLayout buttonColumn = new LinearLayout(activity);
        buttonColumn.setOrientation(LinearLayout.VERTICAL);
        buttonColumn.setFilterTouchesWhenObscured(true);
        for (int i = 0; i < content.buttons.size(); i++) {
            final ToolApprovalPresenter.ButtonSpec spec = content.buttons.get(i);
            Button btn;
            if (spec.danger) {
                btn = createActionButton(activity, spec.label, COLOR_REJECT_BG,
                        COLOR_REJECT_BORDER, COLOR_REJECT_TEXT);
            } else if (spec.primary) {
                btn = createActionButton(activity, spec.label, COLOR_APPROVE_BG,
                        COLOR_APPROVE_BORDER, COLOR_APPROVE_TEXT);
            } else {
                btn = createActionButton(activity, spec.label, COLOR_SECONDARY_BG,
                        COLOR_SECONDARY_BORDER, COLOR_TEXT_PRIMARY);
            }
            btn.setOnTouchListener(obscureBlocker);
            btn.setOnClickListener(new View.OnClickListener() {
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
                    if (ToolApprovalPresenter.ACTION_ONCE.equals(spec.action)) {
                        if (onOnce != null) onOnce.run();
                    } else if (ToolApprovalPresenter.ACTION_SESSION.equals(spec.action)) {
                        if (onSession != null) onSession.run();
                    } else if (ToolApprovalPresenter.ACTION_PERMANENT.equals(spec.action)) {
                        if (onPermanent != null) onPermanent.run();
                    } else {
                        if (onReject != null) onReject.run();
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 44));
            if (i > 0) {
                lp.topMargin = dp(activity, 8);
            }
            buttonColumn.addView(btn, lp);
        }
        card.addView(buttonColumn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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

    private static Button createActionButton(
            Context context,
            String text,
            int bgColor,
            int borderColor,
            int textColor) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setBackground(makeRoundedDrawable(bgColor, borderColor,
                dp(context, 1), dp(context, 10)));
        btn.setFilterTouchesWhenObscured(true);
        btn.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
        return btn;
    }

    private static GradientDrawable makeRoundedDrawable(int fillColor, int strokeColor,
                                                        int strokePx, int radiusPx) {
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
                context.getResources().getDisplayMetrics()));
    }
}
