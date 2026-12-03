package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.util.ActionBarUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * Показывает текстовый файл из assets — используется для "Условий
 * использования" и "Политики конфиденциальности" из раздела "О приложении".
 * Ничего сложнее ScrollView + TextView не нужно, это просто текст.
 */
public class LegalDocumentActivity extends Activity {

    /** Базовое имя документа: "terms_of_use" или "privacy_policy" (язык подбирается автоматически). */
    public static final String EXTRA_ASSET_FILE = "asset_file";

    private static final String[] SUPPORTED_LANGUAGES = {"en", "ru", "uk", "be", "pl", "fr", "es", "pt-BR"};
    public static final String EXTRA_TITLE_RES = "title_res";

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_legal_document);

        int titleRes = getIntent().getIntExtra(EXTRA_TITLE_RES, R.string.app_name);
        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
            getActionBar().setTitle(titleRes);
        }

        String assetFile = getIntent().getStringExtra(EXTRA_ASSET_FILE);
        TextView textView = findViewById(R.id.text_document_body);
        textView.setText(readAsset(resolveAssetPath(assetFile)));
    }

    /**
     * Язык документа = язык, на котором сейчас показано приложение (выбранный
     * в настройках или системный — Context уже обёрнут LocaleHelper). Если
     * такого перевода нет, берём английский.
     */
    private String resolveAssetPath(String baseName) {
        if (baseName == null) return null;
        java.util.Locale locale = getResources().getConfiguration().locale;
        String language = locale.getLanguage();
        String code = "pt".equals(language) ? "pt-BR" : language;
        for (String supported : SUPPORTED_LANGUAGES) {
            if (supported.equals(code)) {
                return "legal/" + baseName + "_" + supported + ".txt";
            }
        }
        return "legal/" + baseName + "_en.txt";
    }

    private String readAsset(String fileName) {
        if (fileName == null) return "";
        StringBuilder sb = new StringBuilder();
        InputStream in = null;
        try {
            in = getAssets().open(fileName);
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (IOException e) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
        return sb.toString();
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
