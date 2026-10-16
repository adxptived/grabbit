"""Критичные проверки Android Lint: они ловят ошибки, из-за которых приложение падает у пользователей.
Остальные замечания lint — только отчёт и сборку не останавливают."""
import sys
import xml.etree.ElementTree as ET

CRITICAL = {
    "MissingPermission",          # вызов API без нужного разрешения (падение 5.1–5.5.1)
    "NewApi",                     # API новее minSdk — падение на старых Android
    "ScheduleExactAlarm",         # точный будильник без проверки разрешения
    "UnspecifiedRegisterReceiverFlag",
    "Instantiatable",             # компонент из манифеста нельзя создать
    "MissingClass",               # в манифесте класс, которого нет
    "ForegroundServiceType",
    "ForegroundServicePermission",
    "NotificationPermission",
    "MissingSuperCall",
    "WrongThread",
    "StringFormatMatches",        # %d вместо %s в строках — падение при форматировании
    "StringFormatInvalid",
    "WrongConstant",
}

path = sys.argv[1]
try:
    root = ET.parse(path).getroot()
except (OSError, ET.ParseError) as e:
    print(f"::error::Нет отчёта lint ({path}): {e}")
    sys.exit(1)

bad = 0
for issue in root.iter("issue"):
    if issue.get("id") not in CRITICAL:
        continue
    loc = issue.find("location")
    where = ""
    if loc is not None:
        f = loc.get("file", "").split("/src/main/")[-1]
        where = f"{f}:{loc.get('line', '?')}"
    print(f"::error::Lint {issue.get('id')}: {where} {issue.get('message')}")
    bad += 1

if bad:
    print(f"::error::Критичных замечаний lint: {bad} — релиз не выпускается")
    sys.exit(1)
print("::notice::Критичных замечаний lint нет")
