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
  xfex -stop                   Stop all wine processes
  xfex -h  | --help            Show this help
EOF
}

case "$1" in
  -h|--help|help)
    usage
    exit 0
    ;;

  -stop|stop)
    stop-all
    exit 0
    ;;

  -mkdrv|mkdrv)
    mkdrv
    exit 0
    ;;

  -i|-install|install)
    # stop stale wine, then install
    $PREFIX/opt/winece/arm64-v8a/bin/wineserver -k 2>/dev/null
    pkill -f ib.exe 2>/dev/null
    pkill -f zenity 2>/dev/null
    install
    exit 0
    ;;

  *)
    # no args → default shell, or launch the given exe
    PROGRAM="$1"
    # (the normal launch flow already lives above — nothing to do here,
    #  just let the script fall through to the code that follows.
    #  If you pasted this at the very END of the file, the "normal run"
    #  block must be ABOVE this dispatcher, so we don't exit.)
    ;;
esac