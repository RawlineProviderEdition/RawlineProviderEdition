<div align="center">

<img src="docs/screenshots/icon.png" width="128" alt="Rawline">

# RawlineMobile

**Android-клиент на ядрах sing-box и Xray**

<p>
<a href="https://www.android.com"><img src="docs/badges/android.svg" alt="Android"></a>
<a href="https://kotlinlang.org"><img src="docs/badges/kotlin.svg" alt="Kotlin"></a>
<a href="https://go.dev"><img src="docs/badges/go.svg" alt="Go"></a>
<a href="https://github.com/SagerNet/sing-box"><img src="docs/badges/sing-box.svg" alt="sing-box"></a>
<a href="https://github.com/XTLS/Xray-core"><img src="docs/badges/xray.svg" alt="Xray"></a>
<a href="https://t.me/raw_comm"><img src="docs/badges/telegram.svg" alt="Telegram"></a>
</p>

</div>

Помимо стандартных протоколов sing-box и Xray поддерживает MRTT, qWDTT, CSQTT, WDTT Plus, FreeTurn, olcRTC, OpenFlux, DNSTT, VayDNS, SlipStream, MasterDNS, CottenDNS, Soar, S3 Bypass и обфускацию WireGuard (wg-obfuscator, Phobos, wgobfs) - с подписками, тестом пинга и раздельной маршрутизацией.

<p align="center">
  <img src="docs/screenshots/home-button.png" width="300" alt="Главный экран с кнопкой подключения">
  &nbsp;&nbsp;
  <img src="docs/screenshots/home-switches.png" width="300" alt="Главный экран с переключателями режимов">
</p>

## Скачать

Свежий APK - в [Releases](https://github.com/ttrroyy/RawlineMobile/releases/latest). Нужен Android 7.0 или новее; сборки есть для arm64-v8a, armeabi-v7a и x86_64. Приложение само сообщает о новых версиях.

## Особенности

**Новые протоколы.** MRTT, qWDTT, CSQTT, WDTT Plus, FreeTurn, olcRTC, OpenFlux, DNS-туннели и S3 Bypass запускаются через оригинальные клиенты этих проектов. Работают как обычные профили: с маршрутизацией, цепочками и тестом пинга.

**Привязка аккаунтов VK и MAX.** Звонки для MRTT, qWDTT, CSQTT и WDTT Plus можно создавать автоматически.

**Деплой сервера.** Сервер MRTT, qWDTT, CSQTT, WDTT Plus или FreeTurn можно развернуть на VPS по SSH прямо из приложения, управлять клиентами и сразу получить ссылку или QR-код профиля. Подробнее - в [docs/vk-relay-deployment.md](docs/vk-relay-deployment.md).

## Протоколы

| Тип | Протоколы |
|---|---|
| Стандартные | VLESS, VMess, Trojan, Shadowsocks, ShadowsocksR, SOCKS, HTTP(S), SSH |
| QUIC | Hysteria, Hysteria2, TUIC, MASQUE |
| VPN | WireGuard, AmneziaWG, OpenVPN, OpenConnect, SSTP |
| Другие прокси | ShadowTLS, NaïveProxy, AnyTLS, Mieru, Snell, Juicity, TrustTunnel |
| VK и WebRTC | MRTT, qWDTT, CSQTT, WDTT Plus, FreeTurn, olcRTC, OpenFlux |
| DNS-туннели | DNSTT, VayDNS, SlipStream, MasterDNS (и StormDNS), CottenDNS, Soar |
| Обфускация WireGuard | wg-obfuscator (маскировка STUN и MEDIA под видеозвонок), Phobos (STUN, MEDIA, TLS, режим SOCKS5), wgobfs |
| S3-хранилище | S3 Bypass |

Также поддерживаются пользовательские outbound, полные конфиги sing-box и Xray, цепочки прокси и дополнительные ядра.

## Как добавить профиль

Кнопка «+» на главном экране: из буфера обмена, по QR-коду, из файла, по ссылке на подписку или вручную. Понимает ссылки всех перечисленных протоколов - в том числе `mrtt://`, `freeturn://`, `qwdtt://`, `csqtt://`, `olcrtc://`, `openflux://`, `dnst://`, `slipnet://`, `masterdns://`, `stormdns://`, `cottendns://`, `soar://` и `phobos://`, - а также JSON-конфиги sing-box и Xray (S3 Bypass импортируется из Xray-конфига с outbound `fedarisha`). Обфускатор WireGuard и ключ Phobos задаются и вручную, в редакторе профиля.

## Сборка

APK собирает CI: [`.github/workflows/ci.yml`](.github/workflows/ci.yml), шаги - в [`.github/actions/android-build`](.github/actions/android-build). Нативные клиенты протоколов собираются отдельно ([`carriers.yml`](.github/workflows/carriers.yml)) из закреплённых коммитов оригинальных репозиториев; готовые файлы лежат в папке [`native`](native), исходные коммиты и контрольные суммы - в [`native-transports.lock.json`](native-transports.lock.json), а `scripts/stage_native_transports.py` проверяет и распаковывает их перед сборкой.

## Лицензия

[GPL-3.0](LICENSE). У клиентов сторонних протоколов свои лицензии - они лежат в приложении рядом с бинарниками (`assets/carrier-licenses`).

## Благодарности

- Ядра: [SagerNet/sing-box](https://github.com/SagerNet/sing-box), [XTLS/Xray-core](https://github.com/XTLS/Xray-core), [RawlineCore](https://github.com/ttrroyy/Rawline)
- Основа клиента: [ThroneForAndroid](https://github.com/throneproj/ThroneForAndroid), [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet)
- VK и WebRTC: [MRTT](https://github.com/ttrroyy/mrtt), [proxy-turn-vk-android](https://github.com/SpaceNeuroX/proxy-turn-vk-android), [amurcanov/csqtt](https://github.com/amurcanov/csqtt), [WDTT Plus](https://github.com/Ivan4537/WDTT-Plus), [free-turn-proxy](https://github.com/hackdiaz-dev/free-turn-proxy), [olcRTC](https://github.com/openlibrecommunity/olcrtc), [OpenFlux](https://github.com/p1neappleXpress/OpenFlux), [openflux-server](https://github.com/wlruscfd/openflux-server)
- DNS-туннели: [dnstt](https://www.bamsoftware.com/software/dnstt/), [VayDNS](https://github.com/net2share/vaydns), [slipstream-rust](https://github.com/Mygod/slipstream-rust), [MasterDnsVPN](https://github.com/masterking32/MasterDnsVPN), [CottenDNS](https://github.com/TaJirax/cottenDNS), [Soar](https://github.com/getlantern/soar), [dnst-url-spec](https://github.com/net2share/dnst-url-spec), [SlipNet](https://github.com/anonvector/SlipNet), [WhiteDNS](https://github.com/WhiteDNS/WhiteDNS-Android)
- S3 Bypass и TrustTunnel: [s3-bypass](https://github.com/SpaceNeuroX/s3-bypass), [Xray-core-fedarisha](https://github.com/Fedarisha/Xray-core-fedarisha), [sing-trusttunnel](https://github.com/xchacha20-poly1305/sing-trusttunnel), [TrustTunnelClient](https://github.com/TrustTunnel/TrustTunnelClient)
- SSTP: [SwiftSSTP](https://github.com/alichdrdzn/swiftsstp)
- Обфускация WireGuard: [wg-obfuscator](https://github.com/ClusterM/wg-obfuscator), [Phobos](https://github.com/Ground-Zerro/Phobos), [xt_wgobfs](https://github.com/infinet/xt_wgobfs), [rs-wgobfs](https://github.com/infinet/rs-wgobfs)
- Прочее: [routeprofiles](https://github.com/throneproj/routeprofiles), [sing-box-dashboard](https://github.com/SagerNet/sing-box-dashboard), [flag-icons](https://github.com/lipis/flag-icons), шрифт [Geologica](https://fonts.google.com/specimen/Geologica)

## Обсуждение и поддержка

[Группа в Telegram](https://t.me/raw_comm)

Понравилось - ставь ⭐ репозиторию: это помогает другим найти проект.
