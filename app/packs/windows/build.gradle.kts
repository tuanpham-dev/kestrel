// On-demand asset pack of the Google Play variant: Kestrel's Windows apps bundle (one file, checked against the catalog's
// SHA-256). tools/play-packs.sh fills src/main/assets (a link to the build disk).
plugins { id("com.android.asset-pack") }

assetPack {
    packName.set("windows")
    dynamicDelivery { deliveryType.set("on-demand") }
}
