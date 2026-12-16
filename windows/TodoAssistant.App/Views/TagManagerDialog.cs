using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Shapes;
using TodoAssistant.App.Controls;
using TodoAssistant.App.Services;
using TodoAssistant.App.ViewModels;
using TodoAssistant.Core.Data;
using TodoAssistant.Core.Models;
using TodoAssistant.Presentation;
using Windows.System;

namespace TodoAssistant.App.Views;

/// <summary>
/// F-05 / N-15: Tag management dialog (create, rename, color edit with 8-color iOS palette,
/// same-name merge with confirmation, soft-delete with undo, usage-count sorting, and reassign colors).
/// Accessible from Plan page tag filter dropdown and Settings › 通用 › 标签管理.
/// </summary>
public sealed class TagManagerDialog : ContentDialog
{
    private readonly TodoRepository _repository;
    private readonly StackPanel _listPanel;
    private readonly TextBox _newTagBox;
    private readonly TextBlock _statusText;
    private readonly Button _reassignBtn;
    private IReadOnlyList<TagUsageSummary> _tags = [];

    public bool WasMutated { get; private set; }

    public TagManagerDialog(TodoRepository repository)
    {
        _repository = repository;
        Title = "管理标签";
        CloseButtonText = "完成";
        DefaultButton = ContentDialogButton.Close;

        var root = new StackPanel { Spacing = 14, Width = 460 };

        // New tag input row
        var addRow = new Grid { ColumnSpacing = 8 };
        addRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        addRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        _newTagBox = new TextBox
        {
            PlaceholderText = "输入新标签名称，按回车创建…",
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(_newTagBox, "新标签名称");
        _newTagBox.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Enter)
            {
                e.Handled = true;
                UiSafe.Run(CreateNewTagAsync, "创建标签");
            }
        };
        Grid.SetColumn(_newTagBox, 0);

        var addBtn = new Button
        {
            Content = "新建标签",
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style,
            Padding = new Thickness(14, 7, 14, 7)
        };
        AutomationProperties.SetName(addBtn, "新建标签");
        addBtn.Click += (_, _) => UiSafe.Run(CreateNewTagAsync, "创建标签");
        Grid.SetColumn(addBtn, 1);

        addRow.Children.Add(_newTagBox);
        addRow.Children.Add(addBtn);

        // Toolbar row (count + reassign colors)
        var toolRow = new Grid { ColumnSpacing = 8 };
        toolRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        toolRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        _statusText = new TextBlock
        {
            Text = "加载中…",
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            VerticalAlignment = VerticalAlignment.Center
        };
        Grid.SetColumn(_statusText, 0);

        _reassignBtn = new Button
        {
            Content = "重新分配颜色",
            Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
            Padding = new Thickness(10, 4, 10, 4)
        };
        AutomationProperties.SetName(_reassignBtn, "按 8 色调色板重新分配全部标签颜色");
        _reassignBtn.Click += (_, _) => UiSafe.Run(ReassignColorsAsync, "重新分配标签颜色");
        Grid.SetColumn(_reassignBtn, 1);

        toolRow.Children.Add(_statusText);
        toolRow.Children.Add(_reassignBtn);

        _listPanel = new StackPanel { Spacing = 8 };
        var scroller = new ScrollViewer
        {
            MaxHeight = 360,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Content = _listPanel
        };

        root.Children.Add(addRow);
        root.Children.Add(toolRow);
        root.Children.Add(scroller);

        Content = root;
        Opened += (_, _) => UiSafe.Run(LoadTagsAsync, "加载标签列表");
    }

    private async Task LoadTagsAsync()
    {
        _tags = await _repository.GetTagsWithUsageCountsAsync();
        RenderList();
    }

    private void RenderList()
    {
        _listPanel.Children.Clear();
        _statusText.Text = _tags.Count == 0
            ? "还没有标签，可在上方输入名称创建。"
            : $"共 {_tags.Count} 个标签（按活跃待办使用次数排序）";
        _reassignBtn.IsEnabled = _tags.Count > 1;

        foreach (TagUsageSummary summary in _tags)
        {
            TagUsageSummary captured = summary;
            var card = new Border
            {
                Background = ThemeResourceLookup.GetBrush(this, "CardSurfaceBrush"),
                BorderBrush = ThemeResourceLookup.GetBrush(this, "CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(10),
                Padding = new Thickness(12, 9, 12, 9)
            };

            var row = new Grid { ColumnSpacing = 10 };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            // Color picker button
            var colorBtn = new Button
            {
                Width = 28,
                Height = 28,
                Padding = new Thickness(0),
                CornerRadius = new CornerRadius(14),
                Background = ThemeResourceLookup.GetBrush(this, "InputFillBrush"),
                BorderThickness = new Thickness(0),
                Content = new Ellipse
                {
                    Width = 14,
                    Height = 14,
                    Fill = new SolidColorBrush(TagBadgeItem.ParseColorOrDefault(captured.Tag.ColorHex))
                }
            };
            AutomationProperties.SetName(colorBtn, $"修改标签「{captured.Tag.Name}」颜色");
            ToolTipService.SetToolTip(colorBtn, "点击切换标签颜色");
            colorBtn.Click += (_, _) => ShowColorPickerFlyout(colorBtn, captured.Tag);
            Grid.SetColumn(colorBtn, 0);

            // Name & count
            var infoStack = new StackPanel { Spacing = 2, VerticalAlignment = VerticalAlignment.Center };
            infoStack.Children.Add(new TextBlock
            {
                Text = captured.Tag.Name,
                Style = Application.Current.Resources["ItemTitleStyle"] as Style,
                MaxLines = 1
            });
            infoStack.Children.Add(new TextBlock
            {
                Text = captured.ActiveTaskCount > 0 ? $"关联 {captured.ActiveTaskCount} 项活跃待办" : "暂未关联活跃待办",
                Style = Application.Current.Resources["CaptionTextStyle"] as Style
            });
            Grid.SetColumn(infoStack, 1);

            // Rename button
            var renameBtn = new Button
            {
                Content = "改名",
                Style = Application.Current.Resources["IosChipButtonStyle"] as Style,
                Padding = new Thickness(10, 4, 10, 4),
                VerticalAlignment = VerticalAlignment.Center
            };
            AutomationProperties.SetName(renameBtn, $"重命名标签「{captured.Tag.Name}」");
            renameBtn.Click += (_, _) => ShowRenameFlyout(renameBtn, captured.Tag);
            Grid.SetColumn(renameBtn, 2);

            // Delete button
            var deleteBtn = new Button
            {
                Style = Application.Current.Resources["IosSubtleIconButtonStyle"] as Style,
                VerticalAlignment = VerticalAlignment.Center,
                Content = new FontIcon
                {
                    Glyph = ActionCopyCatalog.GlyphDelete,
                    FontSize = 13,
                    Foreground = ThemeResourceLookup.GetBrush(this, "DangerSoftFgBrush")
                }
            };
            AutomationProperties.SetName(deleteBtn, $"删除标签「{captured.Tag.Name}」");
            ToolTipService.SetToolTip(deleteBtn, "删除标签（不会删除关联的待办）");
            deleteBtn.Click += (_, _) => ConfirmDeleteTag(deleteBtn, captured);
            Grid.SetColumn(deleteBtn, 3);

            row.Children.Add(colorBtn);
            row.Children.Add(infoStack);
            row.Children.Add(renameBtn);
            row.Children.Add(deleteBtn);
            card.Child = row;
            _listPanel.Children.Add(card);
        }
    }

    private async Task CreateNewTagAsync()
    {
        string name = _newTagBox.Text?.Trim() ?? string.Empty;
        if (string.IsNullOrEmpty(name)) return;

        await _repository.CreateOrGetTagAsync(name);
        _newTagBox.Text = string.Empty;
        WasMutated = true;
        await LoadTagsAsync();
    }

    private void ShowColorPickerFlyout(FrameworkElement anchor, TagItem tag)
    {
        var flyout = new Flyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedLeft };
        var panel = new FlowWrapPanel { HorizontalSpacing = 8, VerticalSpacing = 8, MaxWidth = 220 };

        foreach (string hex in TagPalette.Colors)
        {
            string capturedHex = hex;
            bool isCurrent = string.Equals(tag.ColorHex, capturedHex, StringComparison.OrdinalIgnoreCase);
            var btn = new Button
            {
                Width = 32,
                Height = 32,
                Padding = new Thickness(0),
                CornerRadius = new CornerRadius(16),
                Background = new SolidColorBrush(TagBadgeItem.ParseColorOrDefault(capturedHex)),
                BorderThickness = new Thickness(isCurrent ? 2.5 : 0),
                BorderBrush = ThemeResourceLookup.GetBrush(this, "TextPrimaryBrush")
            };
            AutomationProperties.SetName(btn, $"选择颜色 {capturedHex}");
            btn.Click += (_, _) =>
            {
                flyout.Hide();
                UiSafe.Run(async () =>
                {
                    await _repository.UpdateTagAsync(tag.Id, newColorHex: capturedHex);
                    WasMutated = true;
                    await LoadTagsAsync();
                }, "修改标签颜色");
            };
            panel.Children.Add(btn);
        }

        flyout.Content = panel;
        flyout.ShowAt(anchor);
    }

    private void ShowRenameFlyout(FrameworkElement anchor, TagItem tag)
    {
        var flyout = new Flyout { Placement = FlyoutPlacementMode.BottomEdgeAlignedRight };
        var stack = new StackPanel { Spacing = 10, Width = 260 };

        var nameBox = new TextBox
        {
            Header = "标签名称",
            Text = tag.Name,
            CornerRadius = new CornerRadius(8)
        };
        AutomationProperties.SetName(nameBox, "输入新的标签名称");

        var mergeHint = new TextBlock
        {
            Style = Application.Current.Resources["CaptionTextStyle"] as Style,
            Foreground = ThemeResourceLookup.GetBrush(this, "WarningSoftFgBrush"),
            TextWrapping = TextWrapping.Wrap,
            Visibility = Visibility.Collapsed
        };

        var saveBtn = new Button
        {
            Content = "保存",
            Style = Application.Current.Resources["IosPrimaryButtonStyle"] as Style,
            HorizontalAlignment = HorizontalAlignment.Stretch
        };
        AutomationProperties.SetName(saveBtn, "确认重命名标签");

        TagItem? FindDuplicate(string candidate) =>
            _tags.Select(t => t.Tag).FirstOrDefault(other =>
                !string.Equals(other.Id, tag.Id, StringComparison.Ordinal) &&
                string.Equals(other.Name.Trim(), candidate.Trim(), StringComparison.OrdinalIgnoreCase));

        nameBox.TextChanged += (_, _) =>
        {
            TagItem? dup = FindDuplicate(nameBox.Text ?? string.Empty);
            if (dup is not null)
            {
                mergeHint.Text = $"已存在同名标签「{dup.Name}」，保存后将把当前标签关联的待办合并过去。";
                mergeHint.Visibility = Visibility.Visible;
                saveBtn.Content = "合并到已有标签";
            }
            else
            {
                mergeHint.Visibility = Visibility.Collapsed;
                saveBtn.Content = "保存";
            }
        };

        void Commit()
        {
            string nextName = nameBox.Text?.Trim() ?? string.Empty;
            if (string.IsNullOrEmpty(nextName) || string.Equals(nextName, tag.Name, StringComparison.Ordinal))
            {
                flyout.Hide();
                return;
            }

            TagItem? dup = FindDuplicate(nextName);
            flyout.Hide();
            if (dup is not null)
            {
                UiSafe.Run(async () =>
                {
                    int migrated = await _repository.MergeTagIntoAsync(tag.Id, dup.Id);
                    WasMutated = true;
                    await LoadTagsAsync();
                    MainWindow.ShowGlobalBanner(
                        $"已将「{tag.Name}」合并到「{dup.Name}」（迁移 {migrated} 项关联）",
                        severity: InfoBarSeverity.Success);
                }, "合并标签");
            }
            else
            {
                UiSafe.Run(async () =>
                {
                    await _repository.UpdateTagAsync(tag.Id, newName: nextName);
                    WasMutated = true;
                    await LoadTagsAsync();
                    MainWindow.ShowGlobalBanner($"标签已重命名为「{nextName}」", severity: InfoBarSeverity.Success);
                }, "重命名标签");
            }
        }

        nameBox.PreviewKeyDown += (_, e) =>
        {
            if (e.Key == VirtualKey.Enter)
            {
                e.Handled = true;
                Commit();
            }
        };
        saveBtn.Click += (_, _) => Commit();

        stack.Children.Add(nameBox);
        stack.Children.Add(mergeHint);
        stack.Children.Add(saveBtn);
        flyout.Content = stack;
        flyout.ShowAt(anchor);
    }

    private void ConfirmDeleteTag(FrameworkElement anchor, TagUsageSummary summary)
    {
        ConfirmFlyoutHelper.ShowDestructiveConfirm(
            anchor,
            title: $"删除标签「{summary.Tag.Name}」？",
            description: "仅移除标签与关联关系，不会删除关联的待办任务。",
            confirmText: "删除标签",
            onConfirmedAsync: async () =>
            {
                IReadOnlyList<string> linkedTasks = await _repository.GetTaskIdsForTagAsync(summary.Tag.Id);
                await _repository.SoftDeleteTagAsync(summary.Tag.Id);
                WasMutated = true;
                await LoadTagsAsync();
                MainWindow.ShowUndoBanner(
                    $"已删除标签「{summary.Tag.Name}」",
                    async () => await _repository.RestoreDeletedTagAsync(summary.Tag.Id, linkedTasks));
            });
    }

    private async Task ReassignColorsAsync()
    {
        int changed = await _repository.ReassignTagColorsAsync();
        if (changed > 0)
        {
            WasMutated = true;
            await LoadTagsAsync();
            MainWindow.ShowGlobalBanner($"已按 8 色调色板重新分配 {changed} 个标签颜色", severity: InfoBarSeverity.Success);
        }
        else
        {
            MainWindow.ShowGlobalBanner("所有标签颜色已是均衡分布", severity: InfoBarSeverity.Informational);
        }
    }
}
