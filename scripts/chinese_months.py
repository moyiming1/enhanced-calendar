"""Regenerate the offline month boundaries with lunar_python==1.4.8 (no Android dependency)."""
from datetime import date
from pathlib import Path
from lunar_python import LunarYear, Solar

months = {}
for year in range(1900, 2102):
    for month in LunarYear.fromYear(year).getMonths():
        if month.getYear() != year:
            continue
        start = Solar.fromJulianDay(month.getFirstJulianDay()).toYmd()
        # Negative months denote leap months.
        months[date.fromisoformat(start)] = (month.getMonth(), month.getDayCount())
dates = sorted(months)
for current, following in zip(dates, dates[1:]):
    assert (following - current).days == months[current][1] in (29, 30)
path = Path(__file__).resolve().parents[1] / "app/src/main/assets/chinese-months.csv"
path.write_text("".join(f"{d:%Y%m%d},{months[d][0]},{months[d][1]}\n" for d in dates))
print(dates[0], dates[-1], len(dates))
