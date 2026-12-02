#!/usr/bin/env python3
"""
Generates Zizai's branding overlay (docs/IMPLEMENTATION_PLAN.md P0-06).

Upstream's strings name the product "Dictate" in about 150 English and 100 Simplified Chinese strings, plus
upstream links in strings_dont_translate.xml. Editing those files would conflict on every upstream sync, so
this script writes overriding copies into app/src/zizai/res/, a resource directory that app/build.gradle.kts
attaches to every build type. Build-type resources outrank app/src/main/res, so the overrides win without a
single upstream line changing.

Run it again after every upstream sync (docs/IMPLEMENTATION_PLAN.md §6.1); commit the result:

    python tools/zizai/branding.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MAIN_RES = ROOT / "app" / "src" / "main" / "res"
OUT_RES = ROOT / "app" / "src" / "zizai" / "res"
OUT_NAME = "strings_zizai_branding.xml"

REPO = "https://github.com/zizaiAndroid/zizai"

# Strings where "Dictate" is the verb, not the product, or which only describe a feature that is switched
# off in v1 (Dictate Cloud). They keep upstream's wording.
EN_KEEP = {
    "quick_action__ime_ui_mode_dictate",  # the mic action: "Dictate"
    "setup__floating_button__title",  # "Dictate anywhere (optional)"
    "apptour52__intro_title",  # "Dictate everywhere"
    "dictate__cloud_intro_title",  # "Dictate without an API key"
    "dictate__cloud_activate_btn",  # "Dictate through Dictate Cloud"
}

# Exact values, applied after the brand substitution.
EN_OVERRIDES = {
    "app_name": "Zizai",
    "app_name_full": "Zizai Keyboard",
    "about__made_by": "Based on Dictate Keyboard by DevEmperor,\\na fork of FlorisBoard",
    # Forwarded by Cloudflare Email Routing on zizaikeyboard.com.
    "about__feedback__email": "feedback@zizaikeyboard.com",
    # GIF search is off in v1 (flag: gif): the section can't promise it.
    "settings__media__title": "Emojis &amp; Stickers",
    "florisboard__repo_url": REPO,
    "florisboard__website_url": REPO,
    "florisboard__issue_tracker_url": f"{REPO}/issues",
    "florisboard__privacy_policy_url": "https://zizaikeyboard.com/privacy/",
    "florisboard__changelog_url": f"{REPO}/releases",
    "florisboard__commit_by_hash_url": f"{REPO}/commit/{{hash}}",
    "florisboard__spell_checker_wiki_url": REPO,
    "florisboard__theme_editor_wiki_url": REPO,
    "florisboard__internal_key_codes_url":
        f"{REPO}/blob/main/app/src/main/kotlin/dev/patrickgold/florisboard/ime/text/key/KeyCode.kt",
}

# Upstream calls a keyboard language a "subtype"; people call it a language.
EN_OVERRIDES.update({
    "settings__localization__group_subtypes__label": "Your languages",
    "settings__localization__subtype_add_title": "Add language",
    "settings__localization__subtype_edit_title": "Edit language",
    "settings__localization__suggested_subtype_presets": "Popular languages",
    "settings__localization__suggested_subtype_presets_none_found": "No suggestions. Use the button below to see every language.",
    "settings__localization__subtype_presets": "Choose a language",
    "settings__localization__subtype_presets_view_all": "All languages",
    "settings__localization__subtype_no_subtypes_configured_warning": "No language yet. Tap Add a language below.",
    "settings__localization__display_keyboard_labels_in_subtype_language": "Show key labels in the active language",
    "select_subtype_panel__header": "Choose a language",
    "settings__localization__subtype_error_already_exists": "You already have this language.",
    "settings__localization__subtype_language_pack_auto_message": "This input method turns what you type into characters using a table of about 3 MB. It is fetched once, right after you save this language.",
    "settings__localization__subtype_delete_confirmation_title": "Remove language",
    "settings__localization__subtype_delete_confirmation_warning": "Remove this language from the keyboard?",
    "snygg__rule_element__subtype_panel": "Language panel",
    "snygg__rule_element__subtype_panel_header": "Language panel header",
    "snygg__rule_element__subtype_panel_list": "Language panel list",
    "snygg__rule_element__subtype_panel_list_item": "Language panel list item",
    "snygg__rule_element__subtype_panel_list_item_icon_leading": "Language panel list item icon (leading)",
    "snygg__rule_element__subtype_panel_list_item_text": "Language panel list item text",
    "enum__spelling_language_mode__use_keyboard_subtypes": "Use your keyboard languages",
    "enum__swipe_action__switch_to_prev_subtype": "Switch to previous language",
    "enum__swipe_action__switch_to_next_subtype": "Switch to next language",
})

# The same, in Chinese: 子类型 is no clearer than "subtype".
_ZH_LANGUAGE = {
    "settings__localization__display_keyboard_labels_in_subtype_language": ("按键标签使用键盘的语言", "按鍵標籤使用鍵盤的語言"),
    "select_subtype_panel__header": ("选择语言", "選擇語言"),
    "settings__localization__suggested_subtype_presets_none_found": ("没有建议。用下面的按钮查看所有语言。", "沒有建議。用下面的按鈕查看所有語言。"),
    "settings__localization__subtype_no_subtypes_configured_warning": ("还没有语言。点下面的“添加语言”。", "還沒有語言。點下面的「新增語言」。"),
    "settings__localization__subtype_error_already_exists": ("你已经有这个语言了。", "你已經有這個語言了。"),
    "settings__localization__subtype_language_pack_auto_message": (
        "此输入法使用一个约 3 MB 的码表把你键入的内容转换成汉字。保存此语言后会自动下载一次。",
        "此輸入法使用一個約 3 MB 的碼表把你鍵入的內容轉換成漢字。儲存此語言後會自動下載一次。"),
    "settings__localization__subtype_delete_confirmation_warning": ("从键盘移除这个语言？", "從鍵盤移除這個語言？"),
    "snygg__rule_element__subtype_panel": ("语言面板", "語言面板"),
    "snygg__rule_element__subtype_panel_header": ("语言面板标题", "語言面板標題"),
    "snygg__rule_element__subtype_panel_list": ("语言面板列表", "語言面板列表"),
    "snygg__rule_element__subtype_panel_list_item": ("语言面板列表项", "語言面板列表項"),
    "snygg__rule_element__subtype_panel_list_item_icon_leading": ("语言面板列表项图标", "語言面板列表項圖示"),
    "snygg__rule_element__subtype_panel_list_item_text": ("语言面板列表项文本", "語言面板列表項文字"),
    "enum__spelling_language_mode__use_keyboard_subtypes": ("使用键盘的语言", "使用鍵盤的語言"),
    "enum__swipe_action__switch_to_prev_subtype": ("切换到上一个语言", "切換到上一個語言"),
    "enum__swipe_action__switch_to_next_subtype": ("切换到下一个语言", "切換到下一個語言"),
}

ZH_HANS_OVERRIDES = {
    "app_name": "字在", "app_name_full": "字在输入法",
    "settings__localization__group_subtypes__label": "我的语言",
    "settings__localization__subtype_add_title": "添加语言",
    "settings__localization__subtype_edit_title": "编辑语言",
    "settings__localization__suggested_subtype_presets": "常用语言",
    "settings__localization__subtype_presets": "选择语言",
    "settings__localization__subtype_presets_view_all": "所有语言",
}
ZH_HANT_OVERRIDES = {
    "app_name": "字在", "app_name_full": "字在輸入法",
    "settings__localization__group_subtypes__label": "我的語言",
    "settings__localization__subtype_add_title": "新增語言",
    "settings__localization__subtype_edit_title": "編輯語言",
    "settings__localization__suggested_subtype_presets": "常用語言",
    "settings__localization__subtype_presets": "選擇語言",
    "settings__localization__subtype_presets_view_all": "所有語言",
}
# Upstream's Chinese About screen credits DevEmperor and gives their email; ours must say what the
# English one says, or Chinese users write to the wrong person.
_ZH_LANGUAGE.update({
    "about__made_by": ("基于 DevEmperor 的 Dictate Keyboard，\\nFlorisBoard 的分支",
                       "基於 DevEmperor 的 Dictate Keyboard，\\nFlorisBoard 的分支"),
    "about__feedback__email": ("feedback@zizaikeyboard.com", "feedback@zizaikeyboard.com"),
    # GIF search is off in v1 (flag: gif): the section can't promise it.
    "settings__media__title": ("表情符号和贴纸", "表情符號和貼紙"),
})
for _key, (_hans, _hant) in _ZH_LANGUAGE.items():
    ZH_HANS_OVERRIDES[_key] = _hans
    ZH_HANT_OVERRIDES[_key] = _hant

STRING_RE = re.compile(r'(<string\s+name="([^"]+)"[^>]*>)(.*?)(</string>)', re.DOTALL)
SELF_CLOSING_RE = re.compile(r'<string\s+name="([^"]+)"[^>]*/>')


def read_strings(*files):
    """name -> (open_tag, text) for every <string> in the given files that exist."""
    found = {}
    for f in files:
        if f.exists():
            for m in STRING_RE.finditer(f.read_text(encoding="utf-8")):
                found[m.group(2)] = (m.group(1), m.group(3))
    return found


CJK = "　-〿㐀-鿿＀-￯"


def brand(text, keyboard_name, name):
    text = text.replace("Dictate Keyboard", keyboard_name)
    # Right after an escaped line break (`\n\nDictate`) there is no word boundary, so match that too.
    text = re.sub(r"(?:(?<=\\n)|\b)Dictate\b", name, text)
    if re.search(f"[{CJK}]", name):
        # Upstream's Chinese puts spaces around the Latin "Dictate"; next to Chinese text they now look
        # wrong ("离开 字在 即可"), so drop a space wherever it sits between the name and Chinese.
        text = re.sub(f"(?<=[{CJK}]) (?={re.escape(name)})", "", text)
        text = re.sub(f"(?<={re.escape(name)}) (?=[{CJK}])", "", text)
    return text


def overlay(strings, keyboard_name, name, keep, overrides):
    out = {}
    for key, (tag, text) in strings.items():
        if key not in keep and "Dictate" in text:
            out[key] = (tag, brand(text, keyboard_name, name))
    for key, value in overrides.items():
        tag = strings.get(key, (f'<string name="{key}">', ""))[0]
        out[key] = (tag, value)
    return out


def write(qualifier, entries):
    folder = OUT_RES / qualifier
    folder.mkdir(parents=True, exist_ok=True)
    lines = [
        '<?xml version="1.0" encoding="utf-8"?>',
        "<!-- GENERATED by tools/zizai/branding.py from upstream's strings. Do not edit by hand. -->",
        '<resources xmlns:tools="http://schemas.android.com/tools"'
        ' tools:ignore="ExtraTranslation,MissingTranslation,UnusedResources">',
    ]
    for key in sorted(entries):
        tag, text = entries[key]
        lines.append(f"    {tag}{text}</string>")
    lines.append("</resources>")
    (folder / OUT_NAME).write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    return len(entries)


def main():
    en = read_strings(MAIN_RES / "values" / "strings.xml", MAIN_RES / "values" / "strings_dont_translate.xml")
    zh_cn = read_strings(MAIN_RES / "values-zh-rCN" / "strings.xml")
    # Drafted from zh-CN by OpenCC (tools/han-dict-builder, strings mode; P2-09).
    zh_tw = read_strings(MAIN_RES / "values-zh-rTW" / "strings.xml")
    zh_hk = read_strings(MAIN_RES / "values-zh-rHK" / "strings.xml")
    if not en:
        sys.exit("no upstream strings found; run from the repository")
    counts = {
        "values": write("values", overlay(en, "Zizai Keyboard", "Zizai", EN_KEEP, EN_OVERRIDES)),
        "values-zh-rCN": write("values-zh-rCN", overlay(zh_cn, "字在输入法", "字在", set(), ZH_HANS_OVERRIDES)),
        "values-zh-rTW": write("values-zh-rTW", overlay(zh_tw, "字在輸入法", "字在", set(), ZH_HANT_OVERRIDES)),
        "values-zh-rHK": write("values-zh-rHK", overlay(zh_hk, "字在輸入法", "字在", set(), ZH_HANT_OVERRIDES)),
    }
    for qualifier, n in counts.items():
        print(f"{qualifier}: {n} strings")


if __name__ == "__main__":
    main()
