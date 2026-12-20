if [ ! -f /data/data/app.xodos2/files/home/.config/termux/termux.properties ] && [ ! -e /data/data/app.xodos2/files/home/.termux/termux.properties ]; then
	mkdir -p /data/data/app.xodos2/files/home/.termux
	cp /data/data/app.xodos2/files/usr/share/examples/termux/termux.properties /data/data/app.xodos2/files/home/.termux/
fi
