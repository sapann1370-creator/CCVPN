# CCVPN API v1 — قرارداد اولیه

Base URL در شبیه‌ساز Android: `http://10.0.2.2:8000/`

| Method | Path | شرح |
|---|---|---|
| GET | `/health` | سلامت سرویس |
| GET | `/api/v1/app/bootstrap` | تنظیمات و پروتکل‌ها |
| GET | `/api/v1/countries` | فهرست کشورها |
| GET | `/api/v1/configs/top100` | فهرست رتبه‌بندی؛ فعلاً خالی |
| GET | `/api/v1/collector/status` | وضعیت جمع‌آوری |
| POST | `/api/v1/collector/run` | ثبت درخواست بروزرسانی |
| POST | `/api/v1/tests/results` | ثبت نتیجه تست دستگاه |
| GET | `/api/v1/tests/summary` | خلاصه نتایج تست |

فهرست سرورها تا زمان پیاده‌سازی و اعتبارسنجی منابع واقعی خالی می‌ماند؛ داده نمونه نباید به‌عنوان کانفیگ سالم یا سرعت واقعی نمایش داده شود.
