# 💰 Financier — Smart Finance Management

A finance management app for Android built with Kotlin, featuring a sakura-inspired anime visual theme and AI-powered financial advice via Gemini API.

## ✨ Features

### 📊 Dashboard
- Real-time balance, income & expense tracking
- Filter dashboard totals and recent transactions by account or view all accounts
- 7-day spending trend chart (MPAndroidChart)
- Quick access to recent transactions

### 💳 Transactions
- Full CRUD — Add, Edit, Delete with confirmation
- 12 expense categories with icons
- Custom numpad with thousands separator
- Search & filter by note/category
- Filter by account, current month, or last 30 days
- Date picker for each transaction

### 📋 Budget
- Monthly budget per category with progress bars
- Color-coded indicators (🟢 <70% 🟠 70-90% 🔴 >90%)
- Month navigation (prev/next)
- Current-month spending forecast based on average daily spend, with an over-budget warning
- Add/delete budgets

### 📈 Reports
- **PieChart** — Spending by category with donut hole
- **BarChart** — 6-month income vs expense comparison
- Time filter: Week / Month / Year
- Category breakdown list with percentages
- Export reports to PDF or UTF-8 CSV

### 🤖 AI Chat (Gemini BYOK)
- Financial advice powered by Google Gemini (`gemini-2.5-flash` / `gemini-2.0-flash` / `gemini-2.5-flash-lite`) via per-profile user-supplied API key
- Context-aware — injects aggregated, secret-scrubbed ledger summaries under `<USER_QUERY_DATA>` guardrails
- Offline fallback with keyword-based responses and confirmation-gated `AiActionManager` drafts
- Quick action chips

### 👤 Profile & Settings
- Dark mode switcher synced across `AppThemePreferences` and database settings
- Language switcher (Vietnamese / English)
- Currency switcher (`VND ₫` / `USD $`) with creation-time locked budget currencies
- Manage & soft-archive financial accounts (Cash, Bank, Credit Card, E-Wallet)
- `BIOMETRIC_STRONG` + 6-digit App PIN unlock, `.fnbak` encrypted backup & recovery
- Sign out

## 🛠 Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | Kotlin |
| Architecture | MVVM + LiveData + Repository |
| Database | Room (Schema v10 + explicit migrations) + SQLCipher (256-bit Keystore-wrapped key) |
| Session & Security | In-memory `SessionCache` + `EncryptedSharedPreferences` + Tink + `FLAG_SECURE` |
| Networking | Retrofit + OkHttp (`MODERN_TLS` / `RESTRICTED_TLS`) |
| Charts | MPAndroidChart |
| UI | Material Design 3 (Sakura Light & Dark) |
| Navigation | Jetpack Navigation Component |
| AI | Google Gemini API (BYOK) |

## 🚀 Getting Started

### Prerequisites
- Android Studio Hedgehog / Ladybug or later
- JDK 17 or 21
- Android SDK 34
- Android emulator or device (API 30+)

### Setup
1. Clone the repo and open `Financier-main/`.

2. *(Optional, Debug builds only)* Add a Gemini API key to `local.properties`:
   ```properties
   gemini.api.key=YOUR_GEMINI_API_KEY
   ```

3. Run unit tests & release lint:
   ```bash
   ./gradlew --no-daemon :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintRelease
   ```

### Authentication
- **Debug builds** seed local sample profiles for development testing.
- **Release builds** revoke demo/admin privileges and require registering a local profile (8+ char password, optional App PIN & `BIOMETRIC_STRONG`) or restoring an encrypted `.fnbak` backup.

## 📁 Project Structure

```
app/src/main/java/com/financier/app/
├── common/          # Utils (CurrencyFormatter, SecurityUtils, SessionManager, Constants)
├── data/
│   ├── local/       # Room DB, DAOs, Entities
│   ├── remote/      # Gemini API service + Retrofit client
│   └── repository/  # AI Repository
├── ui/
│   ├── auth/        # Login + Register
│   ├── dashboard/   # Home screen
│   ├── transactions/# Transaction CRUD + Adapter
│   ├── budget/      # Budget tracking
│   ├── reports/     # Charts & analytics
│   ├── ai/          # Gemini AI chat
│   └── profile/     # Settings + Manage Accounts
└── MainActivity.kt
```

## 📄 License

This project is for educational purposes.

---

Built with ❤️ using Kotlin & Jetpack
