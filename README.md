# QC Rack Helper (Android Prototype)

Aplikasi floating overlay **offline** berbasis **Kotlin + AccessibilityService** untuk membantu membaca kartu **Quality Control**, mengekstrak kode rak **setelah `FFL`**, mengurutkan daftar, dan melakukan **auto-scroll + highlight** saat item diklik.

## Aturan Pengurutan
1. **Barang kosong / tidak ada rak (`FFL` hilang)** diletakkan di **paling atas** daftar (badge merah `KOSONG`).
2. Jika ada **lebih dari 1 barang kosong**, diurutkan berdasarkan **nama produk (A–Z / natural)**.
3. Barang yang memiliki rak diurutkan berdasarkan **kode setelah `FFL`** secara **huruf dan angka (natural sort)** — misalnya `H H005` → `P P005` → `R R2` → `R R10` → `R R021C` → `R R174C`.
4. Jika dua barang berada di rak yang sama persis, diurutkan menurut nama produk.

## Cara 1: Build APK via GitHub Actions (Tanpa Android Studio)
1. Ekstrak file ZIP ini di PC atau HP.
2. Buat repositori **Private** baru di GitHub (misalnya `qc-rack-helper`).
3. Unggah seluruh isi folder `QCRackHelper/` ke repositori tersebut — pastikan folder **`.github/workflows/build.yml`** ikut terunggah di root repositori.
   - *(Jika unggah lewat browser, folder `.github` kadang tersembunyi. Solusinya: gunakan `git push`, atau buat file `.github/workflows/build.yml` langsung lewat menu **Add file → Create new file** di GitHub lalu tempel isinya.)*
4. Buka tab **Actions** → workflow **Build Android APK** berjalan otomatis (atau tekan **Run workflow**).
5. Setelah centang hijau, unduh **`QCRackHelper-debug-apk`** di bagian **Artifacts**, ekstrak, lalu instal **`app-debug.apk`**.

## Cara 2: Build APK via Android Studio di PC
1. Ekstrak file ZIP ini.
2. Buka **Android Studio** → **Open** → pilih folder `QCRackHelper`.
3. Tunggu *Gradle Sync* selesai (JDK 17 & Android SDK Platform 34).
4. Klik **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
5. File hasil: `app/build/outputs/apk/debug/app-debug.apk`.

## Persiapan Instalasi di Android 13+ / HyperOS (Poco X6 Pro)
1. Instal `app-debug.apk`.
2. Buka **QC Rack Helper** → **Buka Info Aplikasi (Setelan Terbatas)** → aktifkan **Izinkan setelan terbatas**.
3. Kembali → **Buka Setelan Aksesibilitas** → aktifkan **QC Rack Helper**.
4. Di Info Aplikasi, aktifkan **Autostart** dan atur **Penghemat baterai → Tidak ada pembatasan** agar bubble tidak dimatikan sistem.
