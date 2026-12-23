#!/data/data/app.xodos2/files/usr/bin/bash
# =====================================================================
#  xfex  –  Wine (FEX) launcher
#  All environment variables live in $PREFIX/opt/env  and are sourced
#  below.  Nothing here is hard-coded anymore.
# =====================================================================

#kill -9 $(pgrep -f "termux.x11") &>/dev/null

# -------- LOAD ALL ENVIRONMENT VARIABLES --------
W=$'\e[0;39m'
G=$'\e[1;32m'
C=$'\e[1;36m'
Y=$'\e[1;33m'
R=$'\e[1;31m'
BOLD=$'\e[1m'

export LOG_PATH=/sdcard/XoDos-fex_log
STARTUP_COMPATIBILITY_MODE=1
HOME=/data/data/app.xodos2/files/home
TMPDIR=/data/data/app.xodos2/files/usr/tmp
PREFIX=/data/user/0/app.xodos2/files/usr
export WINE_DISABLE_KERNEL_WRITEWATCH=1 
. $PREFIX/opt/env
source $PREFIX/opt/env || true
#export FAKE_EVDEV_VIBRATION=1
export FAKE_EVDEV_DIR=$PREFIX/tmp/fake-input
lbfakeinput=$PREFIX/lib/libfakeinput.so
if [ -e $lbfakeinput ]; then
export LD_PRELOAD=$PREFIX/lib/libfakeinput.so:$LD_PRELOAD
fi
PREFIX=/data/user/0/app.xodos2/files/usr

WINE_BIN="$PREFIX/opt/winece/arm64-v8a/bin"
for file in "$WINE_BIN"/*; do
    [ -f "$file" ] && [ -x "$file" ] || continue
    ln -sf "$file" "$PREFIX/bin/$(basename "$file")"
done

## fix mangohud ##
[ -f /data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud.so ] && [ -f /data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud_mock.so ] && ! patchelf --print-needed /data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud.so 2>/dev/null | grep -Fq "libMangoHud_mock.so" && patchelf --add-needed /data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud_mock.so /data/data/app.xodos2/files/usr/lib/mangohud/libMangoHud.so

#pkill -f wine
pkill -f ib.exe
pkill -f zenity
$PREFIX/opt/winece/arm64-v8a/bin/wineserver -k


PROGRAM="$1"



# ---------- Auto-detect resolution ----------
if [ "$STARTUP_COMPATIBILITY_MODE" = "1" ]; then
	autores=""
else
	autores=$(DISPLAY=:0 xrandr | grep current | awk '{print $8$9$10}' | tr -d ,)
fi
if [ ! "$autores" = "1280x1024" ] && [ ! "$autores" = "" ]; then
	export RESOLUTION=$autores
	echo "$autores">$PREFIX/opt/last-resolution.conf
elif [ -e $PREFIX/opt/last-resolution.conf ]; then
	export RESOLUTION=$(cat $PREFIX/opt/last-resolution.conf)
fi
save-all(){
echo " ${C} backing up saved games${W}"
pkill -f zenity
#wineserver -k 
unset LD_PRELOAD
export WINEPREFIX=~/.wine
# Backup if needed 
TS=$(date +%Y-%m-%d_%H-%M-%S)
SAVE_FILE="wine-save_${TS}.tar.xz"

if [ -d $WINEPREFIX/drive_c/users ]; then
echo "backing up game save files to ${SAVE_FILE} in home folder"
cd
tar -Jcpvf "$SAVE_FILE"  .wine/drive_c/users/ &>/dev/null
fi
echo "${G} done ✅ ${W} "
}


stop-all(){
echo " ${R} wine, Stopped, ${W}"
pkill -f ib.exe
pkill -f zenity
wineserver -k
}

#stop-all()
# ---------- Hardware detection ----------
CPU_TYPE="$(uname -m)"
if [[ -d /system/app/ && -d /system/priv-app ]]; then
    DISTRO="Android $(getprop ro.build.version.release)"
    MODEL="$(getprop ro.product.brand) $(getprop ro.product.model)"
fi
cpu_info=$(grep -i "Hardware" /proc/cpuinfo)
cpu_info2=$(getprop ro.hardware.chipname)
gpu_info=$(getprop ro.hardware.gpu)
gpu_info2=$(getprop ro.hardware.vulkan)
gpu_info3=$(getprop ro.hardware.egl)
chkgpu="$gpu_info $gpu_info2 $gpu_info3"
chkcpu="$cpu_info $cpu_info2"
ugpu=$(echo "$chkgpu" | tr ' ' '\n' | sort -u | tr '\n' ' ')
ucpu=$(echo "$chkcpu" | grep -o "\bQualcomm\b" )
echo "your GPU is $ugpu "
echo "your CPU is $ucpu $cpu_info2  "

CFG="$PREFIX/opt/drv"

# ---------- virgl toggle ----------
if grep -q 'virgl' "$CFG"; then
    echo "virgl server starting,,,"
    touch "${PREFIX}/opt/virgl/virgl-enabled"
else
  rm -rf "${PREFIX}/opt/virgl/virgl-enabled"
fi

# ---------- optional external config ----------
if  [ -f "$CONFIG_SCRIPT" ]; then
    source "$CONFIG_SCRIPT"
fi

echo "Android Version: $DISTRO"
echo "CPU Type: $CPU_TYPE"
echo "Wine Type: fex"
#echo "DXVK File: $DXVK_FILE"
#echo "Driver File: $DRIVER_FILE"
echo "Cores: $PRIMARY_CORES"
echo "Wine Container: $WINEPREFIX"

# ---------- cores sanity check ----------
if [ "$PRIMARY_CORES" == "" ]; then
    export PRIMARY_CORES=0-1
    echo "export PRIMARY_CORES=$PRIMARY_CORES" > "$PREFIX/cores"
else
    export PRIMARY_CORES=$PRIMARY_CORES
    echo "export PRIMARY_CORES=$PRIMARY_CORES" > "$PREFIX/cores"
fi

# simple setup 
	export DISPLAY=:0
	export XDG_RUNTIME_DIR=$PREFIX/tmp
	export WINEDEBUG=-all
	
if grep -q 'virtio' "$CFG"; then
    echo "Venus server enabled,,,"
    #unset MESA_GLTHREAD
    export VN_DEBUG=vtest
    export VK_ICD_FILENAMES=$PREFIX/share/vulkan/icd.d/virtio_icd.aarch64.json
else
    rm -rf "${PREFIX}/opt/virgl/virgl-enabled"
fi


. $PREFIX/opt/drv 
. $PREFIX/opt/env
#echo $VK_ICD_FILENAMES

# =====================================================================
#  install ()  –  prepares the prefix, installs Wine the first time.
# =====================================================================

mkdrv(){
MYDRIVE='/sdcard/'
WINEPREFIX=$HOME/.wine
mkdir -p "$WINEPREFIX/dosdevices" &>/dev/null
rm -rf $WINEPREFIX/dosdevices/* &>/dev/null
rm -rf "$WINEPREFIX/dosdevices/z:" &>/dev/null
rm -rf "$WINEPREFIX/dosdevices/d:" &>/dev/null
rm -rf "$WINEPREFIX/dosdevices/e:" &>/dev/null
ln -sf /data/data/app.xodos2/files "$WINEPREFIX/dosdevices/z:" &>/dev/null 
ln -sf $MYDRIVE "$WINEPREFIX/dosdevices/d:" &>/dev/null
ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINEPREFIX/dosdevices/e:" &>/dev/null
	
	mkdir -p "$WINEPREFIX/drive_x" &>/dev/null
# Write the correct serial (X in little-endian hex)
echo "58000000" > "$WINEPREFIX/drive_x/.windows-serial"
chmod 771 "$WINEPREFIX/drive_x"

# Create RELATIVE symlink
ln -sfn ../drive_x "$WINEPREFIX/dosdevices/x:"

# Force CD-ROM registry
$PREFIX/opt/winece/arm64-v8a/bin/wine reg add 'HKEY_LOCAL_MACHINE\Software\Wine\Drives' /v 'x:' /t REG_SZ /d 'cdrom' /f &>/dev/null

WINE_USER_DIR=$(find "$WINEPREFIX/drive_c/users" -maxdepth 1 -mindepth 1 -type d | head -n1)
[ -z "$WINE_USER_DIR" ] && WINE_USER_DIR="$WINEPREFIX/drive_c/users/steamuser"
mkdir -p "$WINE_USER_DIR/Desktop" "$WINE_USER_DIR/Documents/Downloads" "$WINE_USER_DIR/Downloads"

rm -rf "$WINE_USER_DIR/Desktop" "$WINE_USER_DIR/Downloads"
mkdir -p /data/data/app.xodos2/files/home/Desktop
mkdir -p /data/data/app.xodos2/files/home/USB_STORAGE
ln -sf /data/data/app.xodos2/files/home/Desktop "$WINE_USER_DIR/Desktop"
ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINE_USER_DIR/Documents/Downloads/"
ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINE_USER_DIR/Downloads"
	
	echo "${C}drive created ${W}"
}


install(){
mkdir -p $PREFIX/opt/apps
cd $PREFIX/opt/apps
unset LD_PRELOAD
export WINEPREFIX=$HOME/.wine
CFG="$PREFIX/opt/drv"

# Backup if needed 
TS=$(date +%Y-%m-%d_%H-%M-%S)
SAVE_FILE="wine-save_${TS}.tar.xz"

if [ -d $WINEPREFIX/drive_c/users ]; then
echo "backing up game save files to ${SAVE_FILE} in home folder"
cd
tar -Jcpvf "$SAVE_FILE"  .wine/drive_c/users/ &>/dev/null
fi

if grep -q 'virtio' "$CFG"; then
    echo "Venus server enabled,,,"
    #unset MESA_GLTHREAD
    export VN_DEBUG=vtest
    export VK_ICD_FILENAMES=$PREFIX/share/vulkan/icd.d/virtio_icd.aarch64.json
else
    rm -rf "${PREFIX}/opt/virgl/virgl-enabled"
fi

. $PREFIX/opt/drv 
. $PREFIX/opt/env

    #  if [ ! -e "$WINEPREFIX/.ready" ]; then
        echo "⏳ cleaning..."
        rm -rf "$WINEPREFIX"        
 #   fi


if [ ! -d $WINEPREFIX ]; then
echo "⏳${C} installing Wine bionic to system please wait,loading check x11 display,,${W}"
	
	sleep 1
	
	unset BOX64_DYNAREC_BIGBLOCK
	unset WINEESYNC
	unset WINEESYNC_TERMUX
	unset BOX64_DYNAREC_CALLRET
	if [ -d $PREFIX/opt/hangover-wine2/lib/wine/aarch64-windows ]; then
		cp -a $PREFIX/opt/hangover-wine2/lib/wine/aarch64-windows/* $PREFIX/opt/winece/arm64-v8a/lib/wine/aarch64-windows/ &>/dev/null
	fi
	#unset $DISPLAY
	taskset -c $PRIMARY_CORES \
	  $PREFIX/opt/winece/arm64-v8a/bin/wine wineboot -u > ${LOG_PATH}_wineboot.txt 2>&1

	if [ ! -e $WINEPREFIX/.update-timestamp ]; then
		RED='\033[1;31m'
		echo -e "${RED}error,,Cannot install. See ${LOG_PATH}_wineboot.txt${W}"
$PREFIX/opt/winece/arm64-v8a/bin/wineserver -k
		rm -rf $WINEPREFIX
		sleep 1
		exit 0
	fi
	export DISPLAY=:0
	echo "disable">$WINEPREFIX/.update-timestamp

	echo "${Y} Installing DirectX vc"
	export WINEPREFIX="$HOME/.wine"
	echo "and Wine components etc,,,,${W}"
	for f in $PREFIX/wincomponents/*.tzst; do
		echo "Extracting components $f to $WINEPREFIX/drive_c/windows/..."
		zstd -d "$f" -c | tar -x -C "$WINEPREFIX/drive_c/windows/" &> null
	done

	echo "${C}Installing Start Menu shortcuts${W}"
	#cp -r $PREFIX/opt/prefix/start/* "$WINEPREFIX/drive_c/ProgramData/Microsoft/Windows/Start Menu"
	WINE_APP="$PREFIX/opt/apps/"
WINE_XOD="$PREFIX/xod/"
START_MENU="$WINEPREFIX/drive_c/ProgramData/Microsoft/Windows/Start Menu/apps"
mkdir -p "$START_MENU"

for DIR in "$WINE_APP" "$WINE_XOD"; do
    [ -d "$DIR" ] || continue

    find "$DIR" -type f \( -iname "*.exe" -o -iname "*.bat" \) -print0 |
    while IFS= read -r -d '' file; do
        name="$(basename "$file")"
        ln -sf "$file" "$START_MENU/$name"
    done
done

	rm -rf "$WINEPREFIX/dosdevices/z:"
	rm -rf "$WINEPREFIX/dosdevices/d:"
	rm -rf "$WINEPREFIX/dosdevices/e:"
	ln -sf /data/data/app.xodos2/files "$WINEPREFIX/dosdevices/z:"
	ln -sf /sdcard/ "$WINEPREFIX/dosdevices/d:"
	ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINEPREFIX/dosdevices/e:"
	
	mkdir -p "$WINEPREFIX/drive_x"
# Write the correct serial (X in little-endian hex)
echo "58000000" > "$WINEPREFIX/drive_x/.windows-serial"
chmod 771 "$WINEPREFIX/drive_x"

# Create RELATIVE symlink
ln -sfn ../drive_x "$WINEPREFIX/dosdevices/x:"

# Force CD-ROM registry
$PREFIX/opt/winece/arm64-v8a/bin/wine reg add 'HKEY_LOCAL_MACHINE\Software\Wine\Drives' /v 'x:' /t REG_SZ /d 'cdrom' /f &>/dev/null
	echo "Installing registry tweaks"
	cp $PREFIX/opt/prefix/marlett.ttf $WINEPREFIX/drive_c/windows/Fonts
	$PREFIX/opt/winece/arm64-v8a/bin/wine regedit $PREFIX/opt/prefix/user.reg
	WINE_USER_DIR=$(find "$WINEPREFIX/drive_c/users" -maxdepth 1 -mindepth 1 -type d | head -n1)
[ -z "$WINE_USER_DIR" ] && WINE_USER_DIR="$WINEPREFIX/drive_c/users/steamuser"
mkdir -p "$WINE_USER_DIR/Desktop" "$WINE_USER_DIR/Documents/Downloads" "$WINE_USER_DIR/Downloads"

rm -rf "$WINE_USER_DIR/Desktop" "$WINE_USER_DIR/Downloads"
mkdir -p /data/data/app.xodos2/files/home/Desktop
mkdir -p /data/data/app.xodos2/files/home/USB_STORAGE
ln -sf /data/data/app.xodos2/files/home/Desktop "$WINE_USER_DIR/Desktop"
ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINE_USER_DIR/Documents/Downloads/"
ln -sf /data/data/app.xodos2/files/home/USB_STORAGE "$WINE_USER_DIR/Downloads"

	echo "Setting directx registry"
	$PREFIX/opt/winece/arm64-v8a/bin/wine regedit $PREFIX/opt/prefix/DefaultDLLsOverrides.reg

	mkdir -p "$WINEPREFIX/xfexmeta"
	$PREFIX/opt/winece/arm64-v8a/bin/wine regedit $PREFIX/opt/prefix/fix-services.reg &>/dev/null
	$PREFIX/opt/winece/arm64-v8a/bin/wine regedit $PREFIX/opt/prefix/mediafoundation/mediafoundation.reg &>/dev/null

	touch $WINEPREFIX/xfexmeta/services-fix-applied
	tar -xf $PREFIX/opt/prefix/fix-fonts.tar.xz -C $WINEPREFIX/drive_c/windows
	touch $WINEPREFIX/xfexmeta/fonts-fix-applied
	touch $WINEPREFIX/xfexmeta/dxdlls-fix-applied

#	if [ ! "$STARTUP_COMPATIBILITY_MODE" = "1" ]; then
#		echo "Installing PhysX 9.10, 7-Zip, Visual C++ Redistributable"
#		DISPLAY=:0 taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine explorer /desktop=shell,640x480 cmd /c "start Z:\\usr\\opt\\apps\\install.bat" >${LOG_PATH}_redist.txt 2>&1
#	fi
if [ -f ~/wine-save.tar.xz ]; then
echo "${G}Restoring game save files to Wine${W}"
cd
tar -xf wine-save.tar.xz 
fi
	sleep 1
	echo "${G}install finished${W}"
touch "$WINEPREFIX/.ready"
fi

cd $PREFIX/opt/apps/
  taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine explorer /desktop=shell,$RESOLUTION $PREFIX/opt/apps/winhandler.exe &
  
echo "⏳loading,,"
}

# =====================================================================
#  Dispatcher  —  add at the very end of the script
# =====================================================================
usage() {
  cat <<EOF
xfex – Wine (FEX) launcher

Usage:
  xfex                         Launch wine desktop / run exe from desktop
  xfex /path/to/app.exe        Launch specific exe from terminal 
  xfex -i  | -install          Install / update wine prefix (with games save backup and restore automatically)
  xfex -mkdrv                  Recreate drive mappings (Z:, D:, E:, X:)
  xfex -stop or xfex -k                  Stop all wine processes
xfex -save or xfex -sv                  back to all wine saved games/ apps

  xfex -h  | --help            Show this help
EOF
}

case "$1" in
  -h|--help|help)
    usage
    exit 0
    ;;

  -stop|-k)
  pkill -f zenity
    stop-all  2>/dev/null
    exit 0
    ;;
 -save|-sv)
 pkill -f zenity
    save-all
    exit 0
    ;;
    
  -mkdrv|mkdrv)
    mkdrv 2>/dev/null
    exit 0
    ;;

  -i|-install|install)
    # stop stale wine, then install
    $PREFIX/opt/winece/arm64-v8a/bin/wineserver -k &>/dev/null
    pkill -f ib.exe &>/dev/null
    pkill -f zenity &>/dev/null
    install  
    exit 0
    ;;

  *)
    # no args → default shell, or launch the given exe
    PROGRAM="$1"

    ;;
esac

if [ $(command -v zenity) ]; then
echo 'chech x11 display'

(
while true; do
  echo "# 🖼️ Initializing graphics...⌛" || exit 0
  sleep 7
  echo "# ⚙️ Starting Wine...⌛" || exit 0
  sleep 7
  echo "# 💻 Preparing windows environment...⌛" || exit 0
  sleep 7
  pkill -f zenity
done
) | env MANGOHUD=0 DISABLE_MANGOHUD=1 LD_PRELOAD="" GTK_THEME=Adwaita:dark zenity --progress --pulsate --auto-close --no-cancel \
--title="XoDos windows launcher" &
fi

PROGRAM="$1"

if [ ! -e $WINEPREFIX/.update-timestamp ]; then
echo "⏳${C}  Wine prefix is missing please wait, installing,,,, check x11 display,,${W}"
install
fi
sleep 1
xusb &
export DISPLAY=:0
# =====================================================================
#  Load all extra config files  (env is already loaded at the top)
# =====================================================================
if [ -f "$PREFIX/opt/env" ]; then
  . $PREFIX/opt/env
fi

if [ -f "$PREFIX/opt/drv" ]; then
  echo "setting drivers"
  . $PREFIX/opt/drv
fi

if [ -f "$PREFIX/opt/hud" ]; then
  echo "setting hud"
  . $PREFIX/opt/hud
fi

if [ -f "$PREFIX/opt/dbg" ]; then
  echo "setting debug"
  . $PREFIX/opt/dbg
fi

if [ -f "$PREFIX/opt/dyna" ]; then
  echo "setting dynarecs"
  . $PREFIX/opt/dyna
fi

if [ -f "$PREFIX/opt/cores" ]; then
  echo "setting cores"
  . $PREFIX/opt/cores
fi

if [ -f "$PREFIX/opt/sync" ]; then
  echo "setting wine sync"
  . $PREFIX/opt/sync
fi

# ---------- cores sanity check #2 ----------
if [ "$PRIMARY_CORES" == "" ]; then
    export PRIMARY_CORES=0-1
    echo "export PRIMARY_CORES=$PRIMARY_CORES" > "$PREFIX/cores"
else
    export PRIMARY_CORES=$PRIMARY_CORES
    echo "export PRIMARY_CORES=$PRIMARY_CORES" > "$PREFIX/cores"
fi

echo "set HUD"
CONFIG_FILE="$PREFIX/opt/hud"
chmod +x $CONFIG_FILE
source $CONFIG_FILE

# =====================================================================
#  Adrenotools branch
# =====================================================================
echo 
# =====================================================================
#  Virtio / Virpipe branches
# =====================================================================
HUDD="$PREFIX/opt/hud"
CFG="$PREFIX/opt/drv"

if grep -q 'virtio' "$CFG"; then
    echo "Venus server enabled,,,"
    #unset MESA_GLTHREAD
    export VN_DEBUG=vtest
    export VK_ICD_FILENAMES=$PREFIX/share/vulkan/icd.d/virtio_icd.aarch64.json
else
    rm -rf "${PREFIX}/opt/virgl/virgl-enabled"
fi

if grep -q 'virpipe' "$CFG"; then
    echo "virgl server enabled,,,"
    #unset MESA_GLTHREAD
   # unset GALLIUM_DRIVER
  #  unset MESA_LOADER_DRIVER_OVERRIDE
  # unset LIBGL_DRIVERS_PATH
   # unset ZINK_DEBUG
   # unset VN_DEBUG
   # unset VK_ICD_FILENAMES
    #unset MANGOHUD
    unset DXVK_HUD
    export MESA_GL_VERSION_OVERRIDE=$MESA_GL_VERSION_OVERRIDE
    export MESA_GLSL_VERSION_OVERRIDE=$MESA_GLSL_VERSION_OVERRIDE
    export MESA_EXTENSION_OVERRIDE=$MESA_EXTENSION_OVERRIDE
    export GALLIUM_DRIVER=virpipe
else
    rm -rf "${PREFIX}/opt/virgl/virgl-enabled" || true l
fi
# =====================================================================
#  Ensure X: (CD-ROM) drive exists — safe on every launch
#  Mirrors Winlator's createDosdevicesSymlinks(container, true)
# =====================================================================
# Create X: drive
if [ ! -e $WINEPREFIX/drive_x/.windows-serial ]; then

mkdir -p "$WINEPREFIX/drive_x"
# Write the correct serial (X in little-endian hex)
echo "58000000" > "$WINEPREFIX/drive_x/.windows-serial"
chmod 771 "$WINEPREFIX/drive_x"
# Create RELATIVE symlink
ln -sfn ../drive_x "$WINEPREFIX/dosdevices/x:"
# Force CD-ROM registry
$PREFIX/opt/winece/arm64-v8a/bin/wine reg add 'HKEY_LOCAL_MACHINE\Software\Wine\Drives' /v 'x:' /t REG_SZ /d 'cdrom' /f &>/dev/null
sleep 1
#PREFIX/opt/winece/arm64-v8a/bin/wineserver -k
fi
# =====================================================================
#  Input bridge
# =====================================================================
if [ -f $PREFIX/bin/ib.exe ]; then
    echo "starting input bridge,,,"
    DISPLAY=:0 taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine explorer start /min /unix $PREFIX/bin/ib.exe &>/dev/null &
fi

export VKD3D_FEATURE_LEVEL=12_0

# =====================================================================
#  Launch the program
# =====================================================================
EXE_DIR=$(dirname "$PROGRAM")
EXE_NAME=$(basename "$PROGRAM")
$PREFIX/opt/winece/arm64-v8a/bin/wine regedit $PREFIX/xod/colors/BreezeDark.reg 

EXE_PATH="$@"
if [ -z "$PROGRAM" ]; then
  echo "Usage: run \"$1\" /path/to/program.exe"
  echo "Usage: or from desktop right click and choose open with wine "
  cd $PREFIX/opt/apps/
  taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine explorer /desktop=shell,$RESOLUTION $PREFIX/opt/apps/winhandler.exe &
else
  echo "loading..$PROGRAM"
  echo $EXE_DIR
  cd "$EXE_DIR"
  if ! grep -q 'winhandler' "$PROGRAM"; then
    cd $PREFIX/opt/apps/
    taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine $PREFIX/opt/apps/winhandler.exe &
    cd "$EXE_DIR"
    sleep 1
    taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine "$EXE_NAME"  &> ${LOG_PATH}_debug.txt  &
  else
    taskset -c $PRIMARY_CORES $PREFIX/opt/winece/arm64-v8a/bin/wine "$EXE_NAME"  &> ${LOG_PATH}_debug.txt  &
  fi
fi

# =====================================================================
#  Optional Steam hook
# =====================================================================
if [ -e $PREFIX/steam/steam.exe ]; then
  echo "steam exist, use desktop shortcut"
fi
echo "wine fex is running..."
sleep 10

pkill -f zenity

