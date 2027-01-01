#!/usr/bin/env python3
"""
Shared EVE UI check definitions and minimal helpers used by both
verify_rules.py and verify_telegram_port.py. Pure Python 3 stdlib.
"""

import re

EVE_UI_ROOT_REL = "android/TMessagesProj/src/main/java/org/telegram/ui/eve"
APP_SRC_ROOTS = (
    "android/TMessagesProj/src",
    "android/TMessagesProj_App/src",
)
BUILDSRC_PREFIX = "android/buildSrc/"
EVE_UI_PACKAGES = (
    "admin",
    "auth",
    "exams",
    "media",
    "notifications",
    "polls",
    "premium",
    "rooms",
    "storage",
)

# Exact equivalent non-Telegram UI ban patterns enforced by both verifiers.
SHARED_UI_BAN_PATTERNS = {
    "xml_setContentView": (r"\bsetContentView\s*\(", "XML setContentView"),
    "xml_r_layout": (r"(?<!android\.)\bR\.layout\.", "XML R.layout reference"),
    "xml_layout_inflater": (r"\bLayoutInflater\b", "XML LayoutInflater"),
    "xml_binding": (r"\bDataBindingUtil\b|\bViewBinding\b", "XML DataBinding/ViewBinding"),
    "compose": (r"@Composable\b|\bComposeView\b|androidx\.compose\.", "Jetpack Compose"),
    "material": (r"com\.google\.android\.material\.", "Material Components"),
    "widget_checkbox": (r"\bandroid\.widget\.CheckBox\b", "android.widget.CheckBox"),
    "appcompat_constraint": (
        r"androidx\.appcompat\.|androidx\.constraintlayout\.",
        "AppCompat/ConstraintLayout",
    ),
}

PROGRESS_BAR_PATTERN = (r"\bandroid\.widget\.ProgressBar\b", "android.widget.ProgressBar")

# Equivalent debt metrics mapped from verify_rules.py key -> (regex, PORT_MANIFEST aggregate key).
SHARED_DEBT_PATTERNS = {
    "gradient_drawable": (r"\bGradientDrawable\b", "gradient_drawable_count"),
    "hardcoded_hex_color": (r"\b0x[Ff][Ff][0-9A-Fa-f]{6}\b", "hardcoded_hex_color_count"),
}

CUSTOM_VIEW_SUBCLASS_PATTERN = (
    r"\bclass\s+\w+(?:<[^>]+>)?\s+extends\s+"
    r"(?:View|LinearLayout|FrameLayout|SizeNotifierFrameLayout)\b"
)

_JAVA_TOKEN_RE = re.compile(
    r'("(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/)'
)


_NON_NEWLINE_RE = re.compile(r"[^\r\n]")


def strip_java_comments(raw):
    """Replace non-CR/LF chars in Java/Kotlin comments with spaces, preserving literals and positions."""
    return _JAVA_TOKEN_RE.sub(
        lambda m: (
            _NON_NEWLINE_RE.sub(" ", m.group(0))
            if m.group(0).startswith(("//", "/*"))
            else m.group(0)
        ),
        raw,
    )


def is_non_negative_int(value):
    """Return True only for non-negative integers (strictly rejecting booleans)."""
    return isinstance(value, int) and not isinstance(value, bool) and value >= 0
