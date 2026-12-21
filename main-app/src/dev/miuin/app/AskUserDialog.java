package dev.miuin.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputFilter;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * Native user-question dialog for the {@code ask_user} tool. Never uses WebView JS dialogs.
 * Shows option buttons when options are provided, otherwise a bounded text input. Back/cancel
 * fails closed via {@link ToolRequestController.AskUserCallback#onCancelled()}.
 */
final class AskUserDialog implements ToolRequestController.DialogHandle {

    static final int MAX_ANSWER_CHARS = 4000;

    private static final int COLOR_CARD = 0xFF18223C;
    private static final int COLOR_CARD_BORDER = 0xFF334674;
    private static final int COLOR_QUESTION_BG = 0xFF09101E;
    private static final int COLOR_QUESTION_BORDER = 0xFF2B3B63;
    private static final int COLOR_TEXT_PRIMARY = 0xFFF1F7FF;
    private static final int COLOR_TEXT_SECONDARY = 0xFFAFC2DD;
    private static final int COLOR_OPTION_BG = 0xFF1B2B4E;
    private static final int COLOR_OPTION_BORDER = 0xFF338778;
    private static final int COLOR_OPTION_TEXT = 0xFFE8F7FF;
    private static final int COLOR_CANCEL_BG = 0xFF3B1E2B;
    private static final int COLOR_CANCEL_BORDER = 0xFF8C3E53;
    private static final int COLOR_CANCEL_TEXT = 0xFFFFB4C4;
    private static final int COLOR_INPUT_BG = 0xFF09101E;
    private static final int COLOR_INPUT_BORDER = 0xFF2B3B63;

    private final Dialog dialog;
    private boolean decided = false;

    private AskUserDialog(Dialog dialog) {
        this.dialog = dialog;
    }

    static AskUserDialog show(
            final Activity activity,
            final String question,
            final List<String> options,
            final ToolRequestController.AskUserCallback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || callback == null) {
            return null;
        }
        final Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        final AskUserDialog handle = new AskUserDialog(dialog);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedDrawable(COLOR_CARD, COLOR_CARD_BORDER,
                dp(activity, 1), dp(activity, 16)));
        int pad = dp(activity, 16);
        card.setPadding(pad, pad, pad, pad);
        card.setFilterTouchesWhenObscured(true);

        TextView titleView = new TextView(activity);
        titleView.setText("模型向你提问");
        titleView.setTextColor(COLOR_TEXT_PRIMARY);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView questionView = new TextView(activity);
        questionView.setText(question == null ? "" : question);
        questionView.setTextColor(COLOR_TEXT_PRIMARY);
        questionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        questionView.setTextIsSelectable(true);
        questionView.setLineSpacing(dp(activity, 2), 1.0f);
        int qpad = dp(activity, 10);
        questionView.setPadding(qpad, qpad, qpad, qpad);
        questionView.setBackground(makeRoundedDrawable(
                COLOR_QUESTION_BG, COLOR_QUESTION_BORDER, dp(activity, 1), dp(activity, 10)));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = dp(activity, 12);
        qlp.bottomMargin = dp(activity, 12);
        card.addView(questionView, qlp);

        final EditText answerInput;
        if (options != null && !options.isEmpty()) {
            answerInput = null;
            ScrollView scroll = new ScrollView(activity);
            LinearLayout optionColumn = new LinearLayout(activity);
            optionColumn.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < options.size(); i++) {
                final String option = options.get(i);
                Button optionBtn = createButton(activity, option, COLOR_OPTION_BG,
                        COLOR_OPTION_BORDER, COLOR_OPTION_TEXT);
                optionBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (handle.decided) {
                            return;
                        }
                        handle.decided = true;
                        callback.onAnswered(option == null ? "" : option);
                        handle.dismiss();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 44));
                if (i > 0) {
                    lp.topMargin = dp(activity, 8);
                }
                optionColumn.addView(optionBtn, lp);
            }
            scroll.addView(optionColumn, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            answerInput = new EditText(activity);
            answerInput.setTextColor(COLOR_TEXT_PRIMARY);
            answerInput.setHintTextColor(0xFF6F7E9E);
            answerInput.setHint("输入回答…");
            answerInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            answerInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            answerInput.setSingleLine(false);
            answerInput.setMinLines(2);
            answerInput.setMaxLines(6);
            answerInput.setFilters(new InputFilter[] {
                    new InputFilter.LengthFilter(MAX_ANSWER_CHARS)
            });
            answerInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            int ipad = dp(activity, 10);
            answerInput.setPadding(ipad, ipad, ipad, ipad);
            answerInput.setBackground(makeRoundedDrawable(
                    COLOR_INPUT_BG, COLOR_INPUT_BORDER, dp(activity, 1), dp(activity, 10)));
            card.addView(answerInput, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            Button submitBtn = createButton(activity, "提交回答", COLOR_OPTION_BG,
                    COLOR_OPTION_BORDER, COLOR_OPTION_TEXT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 44));
            slp.topMargin = dp(activity, 10);
            submitBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (handle.decided) {
                        return;
                    }
                    String answer = answerInput.getText() == null
                            ? "" : answerInput.getText().toString();
                    if (answer.trim().isEmpty()) {
                        answerInput.setError("回答不能为空。");
                        return;
                    }
                    if (answer.length() > MAX_ANSWER_CHARS) {
                        answerInput.setError("回答过长。");
                        return;
                    }
                    handle.decided = true;
                    callback.onAnswered(answer);
                    handle.dismiss();
                }
            });
            card.addView(submitBtn, slp);
        }

        Button cancelBtn = createButton(activity, "取消", COLOR_CANCEL_BG,
                COLOR_CANCEL_BORDER, COLOR_CANCEL_TEXT);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handle.decided) {
                    return;
                }
                handle.decided = true;
                callback.onCancelled();
                handle.dismiss();
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 44));
        clp.topMargin = dp(activity, 8);
        card.addView(cancelBtn, clp);

        dialog.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                if (!handle.decided) {
                    handle.decided = true;
                    callback.onCancelled();
                }
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (!handle.decided) {
                    handle.decided = true;
                    callback.onCancelled();
                }
            }
        });

        dialog.setContentView(card);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = activity.getResources().getDisplayMetrics();
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = Math.min(dp(activity, 520), (int) (dm.widthPixels * 0.92f));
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

    private static Button createButton(Context context, String text,
                                       int bgColor, int borderColor, int textColor) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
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
