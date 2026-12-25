# USB Tether

[![CI](https://github.com/alihanagus1-ops/usb-tether/actions/workflows/ci.yml/badge.svg)](https://github.com/alihanagus1-ops/usb-tether/actions/workflows/ci.yml)
[![Lisans: MIT](https://img.shields.io/badge/Lisans-MIT-green.svg)](LICENSE)

[English Documentation (README.md)](README.md)

Android telefonunuzun hücresel internetini **USB kablosu üzerinden** Windows bilgisayarınızda kullanmanızı sağlayan, **root gerektirmeyen** açık kaynaklı kişisel internet paylaşım aracı (PdaNet+ benzeri).

- **Android uygulaması (Kotlin + Jetpack Compose):** Yalnızca `127.0.0.1:1080` adresini dinleyen SOCKS5 (TCP + UDP-over-TCP v2) ön plan servisi.
- **Windows uygulaması (Python + Tkinter + `sing-box` v1.14+):** Tek tıkla `adb forward` kuran, TUN sanal ağ arayüzüyle tüm PC trafiğini telefona yönlendiren, DNS'i TCP üzerinden çözen ve kapandığında ağ ayarlarını temizleyen masaüstü uygulaması.

---

## Ekran Görüntüleri

<p align="center">
  <img src="docs/screenshots/windows-client.png" alt="USB Tether Windows İstemcisi" width="520" />
</p>

> *Android ekran görüntüleri cihaz kilidi açılıp alındıktan sonra eklenecektir.*

---

## Mimari

```mermaid
flowchart LR
    A["Windows Uygulamaları<br/>(Tarayıcı, Oyun, CLI)"] --> B["sing-box TUN<br/>(USBTetherTun)"]
    B -->|"TCP + TCP üzerinden DNS<br/>+ UDP-over-TCP v2"| C["adb forward<br/>tcp:1080 → tcp:1080"]
    C -->|"USB Kablosu"| D["Android Uygulaması<br/>SOCKS5 @ 127.0.0.1:1080"]
    D --> E["Telefon Mobil Veri /<br/>Varsayılan Ağ"]
```

Standart `adb forward` yalnızca TCP taşır. Bu yüzden UDP trafiğini (QUIC/HTTP3, NTP, sesli görüşme, oyunlar) taşımak için `sing-box`'ın resmi **UDP-over-TCP v2** (`sp.v2.udp-over-tcp.arpa`) protokolü kullanılır.

---

## Özellikler

### Android Uygulaması
- Saf Kotlin **SOCKS5 (RFC 1928)** sunucusu (IPv4, alan adı ve IPv6 desteği).
- **UDP-over-TCP v2 (UoT)** desteği (hem `isConnect = 0` paket modu hem `isConnect = 1` bağlı mod).
- **Güvenlik:** Sunucu yalnızca `127.0.0.1` loopback adresini dinler; Wi-Fi veya mobil ağ üzerinden dışarıya açılmaz.
- **Ön Plan Servisi:** Ekran kapalıyken çalışmaya devam eder; bildirimde canlı yükleme/indirme/toplam veri ve **Durdur** düğmesi gösterir.
- Türkçe Material 3 arayüz: **Başlat / Durdur**, bağlantı durumu, aktif ağ (`Hücresel veri` / `Wi-Fi`), aktif/toplam bağlantı sayısı ve sıfırlanabilir veri sayaçları.
- Performans iyileştirmeleri (v1.1.0): `128 KB` TCP aktarım tamponu, `256 KB` soket gönderme/alma tamponları, `64 KB` tamponlu UoT okuma ve yeniden kullanılan paket tamponları, `60 sn` bellek içi DNS önbelleği ve `512` eşzamanlı bağlantı limiti.

### Windows Uygulaması
- Harici `pip` bağımlılığı yoktur (sadece Python standart kütüphanesi + `tkinter`).
- Güncel **`sing-box` v1.14+** ayar formatı (`type: "tcp"` DNS, `action: "sniff"`, `action: "hijack-dns"`, `default_domain_resolver`).
- DNS sızıntısını önlemek için DNS sorgularını `detour: "socks-out"` ile TCP üzerinden çözer (`cache_capacity: 4096`).
- Varsayılan `warn` günlük seviyesi (isteğe bağlı **Ayrıntılı günlük** kutusu) ve toplu arayüz günlük güncellemesi ile yoğun kullanımda takılma yapmaz.
- Açıp kapatılabilir **UDP Desteği (UoT v2)** onay kutusu (varsayılan açık).
- **Kes**'e basınca veya pencere kapanınca `sing-box` düzgün kapatılır, `adb forward` kaldırılır, geçici ayar dosyası silinir ve DNS önbelleği temizlenir.
- [build_exe.ps1](windows-app/build_exe.ps1) ile `sing-box.exe` gömülü, yönetici iznini otomatik isteyen, konsolsuz ve ikonlu tek dosya **`USB-Tether.exe`** üretilebilir.

---

## Gereksinimler

- USB Hata Ayıklama açık **Android telefon** (Android 8.0 / API 26+)
- **USB veri kablosu**
- **Windows 10/11 PC**
- **Android `platform-tools` (`adb`)** — [developer.android.com](https://developer.android.com/tools/releases/platform-tools) adresinden indirilebilir veya Android Studio ile gelir.
- *(Yalnızca kaynak koddan derlemek için)* **Python 3.11+**, **JDK 17** ve **`sing-box` v1.14+**

---

## Hızlı Başlangıç

1. [Releases](https://github.com/alihanagus1-ops/usb-tether/releases) sayfasından **`app-debug.apk`** ve **`USB-Tether.exe`** dosyalarını indirin (veya aşağıdan kaynak koddan derleyin).
2. Telefonda **USB Hata Ayıklama**'yı açın (*Ayarlar → Telefon Hakkında → Yapı Numarası'na 7 kez dokun → Geliştirici Seçenekleri → USB Hata Ayıklama*).
3. APK'yı telefona yükleyin:
   ```powershell
   adb install -r app-debug.apk
   ```
4. Telefonda Wi-Fi'yi kapatıp **Mobil Veriyi** açın, **USB Tether** uygulamasında **Başlat**'a basın.
5. Bilgisayarda **`USB-Tether.exe`**'ye çift tıklayın, yönetici (UAC) iznini onaylayın ve **Bağlan**'a basın.
6. İşiniz bitince **Kes**'e basın veya pencereyi kapatın — ağ ayarları otomatik olarak eski haline döner.

---

## Kaynak Koddan Derleme

### Android APK
```powershell
cd android-app
.\gradlew.bat testDebugUnitTest assembleDebug
```
Çıktı: `android-app/app/build/outputs/apk/debug/app-debug.apk`

### Windows Tek Dosya `.exe`
```powershell
cd windows-app
.\build_exe.ps1
```
Çıktı: Proje kök klasöründe `USB-Tether.exe`

---

## Doğrulama Testleri

- **Dış IP kontrolü** (telefonun mobil veri IP'sini göstermelidir):
  ```powershell
  curl.exe https://api.ipify.org
  ```
- **Gerçek UDP testi** (NTP, port 123):
  ```powershell
  py -c "import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.settimeout(5); s.sendto(b'\x1b'+47*b'\0',('pool.ntp.org',123)); d,a=s.recvfrom(1024); print('UDP BASARILI:', a, len(d), 'bayt')"
  ```

---

## Teşekkür ve Lisans

- TUN yönlendirmesi ve UDP-over-TCP v2 protokolü için [**sing-box**](https://github.com/SagerNet/sing-box) (SagerNet) kullanılmıştır.
- [MIT Lisansı](LICENSE) altında yayınlanmıştır.
