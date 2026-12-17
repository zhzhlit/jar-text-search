package io.github.jartextsearch.settings;

import com.intellij.openapi.options.Configurable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.FormBuilder;
import com.intellij.util.ui.UIUtil;
import io.github.jartextsearch.index.JarSearchIndexService;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.util.Objects;

public class JarTextSearchConfigurable implements Configurable {

    private JPanel rootPanel;
    private JBTextArea priorityPrefixesArea;
    private JBCheckBox searchResourcesCheckBox;
    private JBCheckBox caseSensitiveCheckBox;
    private JBTextField resourceExtensionsField;
    private JBTextField excludeJarSuffixesField;
    private JSpinner maxResultsSpinner;

    @Override
    public @Nls(capitalization = Nls.Capitalization.Title) String getDisplayName() {
        return "Jar Text Search";
    }

    @Override
    public @Nullable JComponent createComponent() {
        priorityPrefixesArea = new JBTextArea(4, 48);
        priorityPrefixesArea.setLineWrap(true);
        priorityPrefixesArea.setWrapStyleWord(true);

        JBLabel prefixHint = new JBLabel(
                "Comma or newline separated package prefixes ranked first (e.g. com.mycompany., org.myteam.). Leave empty for default ranking."
        );
        prefixHint.setComponentStyle(UIUtil.ComponentStyle.SMALL);
        prefixHint.setFontColor(UIUtil.FontColor.BRIGHTER);

        searchResourcesCheckBox = new JBCheckBox("Search resource files inside JARs (.xml, .properties, .yml, META-INF/services/*)");
        caseSensitiveCheckBox = new JBCheckBox("Case-sensitive search by default");

        resourceExtensionsField = new JBTextField();
        excludeJarSuffixesField = new JBTextField();
        maxResultsSpinner = new JSpinner(new SpinnerNumberModel(200, 20, 2000, 20));

        JButton clearCacheBtn = new JButton("Clear Index Cache");
        clearCacheBtn.addActionListener(e -> {
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                JarSearchIndexService service = project.getServiceIfCreated(JarSearchIndexService.class);
                if (service != null) {
                    service.clearCache();
                }
            }
            Messages.showInfoMessage("JAR search index cache cleared.", "Jar Text Search");
        });

        JPanel cacheRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        cacheRow.add(clearCacheBtn);

        rootPanel = FormBuilder.createFormBuilder()
                .addLabeledComponent(new JBLabel("Priority package prefixes:"), new JBScrollPane(priorityPrefixesArea), 1, true)
                .addComponent(prefixHint)
                .addVerticalGap(8)
                .addComponent(searchResourcesCheckBox)
                .addComponent(caseSensitiveCheckBox)
                .addVerticalGap(8)
                .addLabeledComponent(new JBLabel("Resource file extensions:"), resourceExtensionsField, 1, false)
                .addLabeledComponent(new JBLabel("Exclude JAR suffixes:"), excludeJarSuffixesField, 1, false)
                .addLabeledComponent(new JBLabel("Max results:"), maxResultsSpinner, 1, false)
                .addVerticalGap(12)
                .addComponent(cacheRow)
                .addComponentFillVertically(new JPanel(), 0)
                .getPanel();

        reset();
        return rootPanel;
    }

    @Override
    public boolean isModified() {
        JarTextSearchSettings s = JarTextSearchSettings.getInstance();
        return !Objects.equals(priorityPrefixesArea.getText(), s.priorityPackagePrefixes)
                || searchResourcesCheckBox.isSelected() != s.searchResources
                || caseSensitiveCheckBox.isSelected() != s.caseSensitive
                || !Objects.equals(resourceExtensionsField.getText(), s.resourceExtensions)
                || !Objects.equals(excludeJarSuffixesField.getText(), s.excludeJarSuffixes)
                || !Objects.equals(maxResultsSpinner.getValue(), s.maxResults);
    }

    @Override
    public void apply() {
        JarTextSearchSettings s = JarTextSearchSettings.getInstance();
        s.priorityPackagePrefixes = priorityPrefixesArea.getText().trim();
        s.searchResources = searchResourcesCheckBox.isSelected();
        s.caseSensitive = caseSensitiveCheckBox.isSelected();
        s.resourceExtensions = resourceExtensionsField.getText().trim();
        s.excludeJarSuffixes = excludeJarSuffixesField.getText().trim();
        s.maxResults = (Integer) maxResultsSpinner.getValue();
    }

    @Override
    public void reset() {
        JarTextSearchSettings s = JarTextSearchSettings.getInstance();
        priorityPrefixesArea.setText(s.priorityPackagePrefixes);
        searchResourcesCheckBox.setSelected(s.searchResources);
        caseSensitiveCheckBox.setSelected(s.caseSensitive);
        resourceExtensionsField.setText(s.resourceExtensions);
        excludeJarSuffixesField.setText(s.excludeJarSuffixes);
        maxResultsSpinner.setValue(s.maxResults);
    }
}
