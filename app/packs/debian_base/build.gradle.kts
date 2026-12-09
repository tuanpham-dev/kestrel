// On-demand asset pack of the Google Play variant: the Debian base image (no desktop; Plasma and GNOME are installed from Debian) (manifest, signature, chunks). The files
// come from tools/play-packs.sh into src/main/assets (a link to the build disk); the app reads them back through Google
// Play's asset delivery and checks the image's signature as for any download.
plugins { id("com.android.asset-pack") }

assetPack {
    packName.set("debian_base")
    dynamicDelivery { deliveryType.set("on-demand") }
}
