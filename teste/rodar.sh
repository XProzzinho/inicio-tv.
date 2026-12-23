#!/bin/bash
# Teste do Início TV numa TV Android virtual: instala, abre, aperta o controle e tira prints.
set -x
mkdir -p prints
adb wait-for-device
adb shell settings put global window_animation_scale 0
adb install -r -g inicio-tv.apk
adb install -r -g lumi-tv.apk || true
adb logcat -c

foto() { adb exec-out screencap -p > "prints/$1.png"; }
tecla() { adb shell input keyevent "$1"; sleep 2; }

# 1) Abre o Início TV
adb shell am start -W -n com.geanalves.tvhome/.MainActivity
sleep 20
foto 01-inicio
# 2) Anda com o controle pela tela
tecla DPAD_DOWN; foto 02-baixo
tecla DPAD_RIGHT; tecla DPAD_RIGHT; foto 03-direita
tecla DPAD_UP; tecla DPAD_UP; foto 04-topo
tecla DPAD_CENTER; sleep 3; foto 05-ok-no-topo
# 3b) Brilho na lateral: Ajustes > Brilho, abaixa 3 vezes
adb shell appops set com.geanalves.tvhome SYSTEM_ALERT_WINDOW allow
tecla BACK
adb shell am start -n com.geanalves.tvhome/.MainActivity -e abrir brilho; sleep 3; foto 05c-brilho-100
tecla DPAD_DOWN; tecla DPAD_DOWN; tecla DPAD_DOWN; tecla DPAD_DOWN; foto 05d-brilho-60
tecla DPAD_UP; tecla DPAD_UP; tecla DPAD_UP; tecla BACK
tecla BACK
# 3c) Tela de descanso (hora no centro)
adb shell am start -n com.geanalves.tvhome/.MainActivity -e abrir descanso; sleep 20; foto 05e-descanso
tecla BACK
# 3c2) Modo claro com o céu animado e a ilha de vidro
adb shell am start -n com.geanalves.tvhome/.MainActivity; sleep 6; for i in 1 2 3; do foto 05e2-claro-$i; sleep 1; done
# 3d) Modo escuro (céu azul com estrelas)
adb shell am start -n com.geanalves.tvhome/.MainActivity -e abrir modo; sleep 4; for i in 1 2 3 4 5 6 7 8 9 10 11 12; do foto 05f-escuro-$i; sleep 0.4; done
tecla DPAD_DOWN; sleep 2; foto 05g-escuro-foco
adb shell am start -n com.geanalves.tvhome/.MainActivity -e efeito natal; sleep 3; foto 05h-natal
adb shell am start -n com.geanalves.tvhome/.MainActivity -e efeito ano; sleep 3; foto 05i-ano
adb shell am start -n com.geanalves.tvhome/.MainActivity -e efeito namorados; sleep 3; foto 05j-namorados
adb shell am start -n com.geanalves.tvhome/.MainActivity -e efeito chuva; sleep 3; foto 05k-chuva
adb shell am start -n com.geanalves.tvhome/.MainActivity -e efeito nada; sleep 2
adb shell am start -n com.geanalves.tvhome/.MainActivity -e teste favs8; sleep 4; foto 05k2-barra-8apps
tecla DPAD_DOWN; tecla DPAD_DOWN; sleep 1; foto 05k3-barra-foco
for i in 1 2 3 4 5 6 7 8; do tecla DPAD_RIGHT; done; foto 05k4-barra-foco-todos
# 3e) Céu de verdade do modo escuro (lua, nuvens, chuva)
for c in estrelado nuvens chuva tempestade crescente nascendo fina; do adb shell am start -n com.geanalves.tvhome/.MainActivity -e ceu $c; sleep 4; foto 05l-ceu-$c; done
adb shell am start -n com.geanalves.tvhome/.MainActivity -e ceu real; sleep 3; foto 05l-ceu-real
adb shell am start -n com.geanalves.tvhome/.MainActivity -e abrir modo; sleep 8
# 3) Volume (o número na tela)
tecla VOLUME_UP; foto 06-volume
# 4) Tela de todos os apps
adb shell am start -W -n com.geanalves.tvhome/.AppsActivity
sleep 6; foto 07-todos-os-apps
tecla BACK
# 5) Lumi TV aberto pelo Início TV (perfil recebido)
adb shell am start -W -n com.geanalves.tvonline/.IptvActivity || true
sleep 15; foto 08-lumi-tv
tecla HOME; sleep 4; foto 09-home

# 6) Jarvis: ajustes, e o botão do microfone (com a Acessibilidade do Início ligada)
adb shell am start -n com.geanalves.tvhome/.JarvisActivity --ez ajustes true; sleep 5; foto 10-jarvis-ajustes
tecla DPAD_DOWN; tecla DPAD_DOWN; foto 10b-jarvis-ajustes-foco
tecla BACK; tecla BACK
adb shell settings put secure enabled_accessibility_services com.geanalves.tvhome/com.geanalves.tvhome.VolumeService
adb shell settings put secure accessibility_enabled 1
sleep 10
adb shell dumpsys accessibility > prints/acessibilidade.txt
# Na tela inicial do Início
adb shell am start -n com.geanalves.tvhome/.MainActivity; sleep 5
adb shell input keyevent SEARCH; sleep 1; foto 11-jarvis-ouvindo
sleep 10; foto 12-jarvis-depois
tecla BACK
# Dentro de outro app (Lumi TV): precisa da Acessibilidade
# (o "input keyevent" do adb não passa pela Acessibilidade: aperta a tecla "de verdade" pelo emulador)
adb shell am start -n com.geanalves.tvonline/.IptvActivity; sleep 8
adb emu event send EV_KEY:KEY_SEARCH:1 EV_SYN:0:0; sleep 0.2; adb emu event send EV_KEY:KEY_SEARCH:0 EV_SYN:0:0
sleep 1; foto 13-jarvis-em-outro-app
sleep 3; tecla BACK

# Erros: o app travou?
adb logcat -d > prints/logcat.txt
grep -n -A25 "FATAL EXCEPTION" prints/logcat.txt > prints/travou.txt || echo "Nenhum travamento" > prints/travou.txt
adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" > prints/tela-atual.txt || true
exit 0
