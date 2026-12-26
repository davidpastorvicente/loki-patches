<!-- HEADER_START -->
# <img src="../../assets/icons/com.google.android.apps.photos.png" width="36" height="36" align="top" alt=""> Google Photos

![version](https://img.shields.io/badge/version-8.4.0.1038368332-2563eb?style=for-the-badge&labelColor=0d1117) ![patches](https://img.shields.io/badge/patches-8-14b8a6?style=for-the-badge&labelColor=0d1117) ![file](https://img.shields.io/badge/file-APKM%20%28Android%208%2B%29-0ea5e9?style=for-the-badge&labelColor=0d1117) ![menu](https://img.shields.io/badge/menu-Account%20menu-6e7681?style=for-the-badge&labelColor=0d1117)

[← All apps](../../README.md#apps)&nbsp;&nbsp;•&nbsp;&nbsp;`com.google.android.apps.photos`&nbsp;&nbsp;•&nbsp;&nbsp;[v3.11.0](https://github.com/lokesh-sparrow/loki-patches/releases/tag/v3.11.0)

**🎯 Supported versions:** `8.2.1.1030356022` · `8.4.0.1038368332`
<!-- HEADER_END -->

## Features

| Feature | What you get |
|---|---|
| 💾 **Unlimited backup** | Photos and videos back up at original quality without counting against your Google storage. A newly backed-up photo reads "This item doesn't take up space in your account storage". |
| 📷 **Real camera folder** | Only `DCIM/Camera` counts as Camera. Screenshots and other apps' DCIM folders become ordinary folders you choose in Photos › Backup › Backup device folders. |
| 🔑 **Google sign-in** | Sign-in and notifications go through MicroG; the "This device isn't Play Protect certified" screen is never shown. Place search in **Edit location** works too. |
| 👯 **Next to the original** | Installs as `com.google.android.apps.photos.loki` beside the preinstalled Photos; nothing has to be uninstalled. |

**Where Loki Patches lives:** the account menu - tap your avatar in the top right.

## What to expect

- **Photos uploaded before the patch stay charged.** Google decides what an upload costs once, at upload time; existing photos are not re-evaluated.
- **The phone shows as a Pixel XL** in your Google account's device list. That is the identity every upload reports.
- **Creations Google renders on its servers** (memories, collages, animations) still use your quota.
- **Sign in inside the patched app only.** Uploads made by the stock app are charged as usual.
- **Background backup on Samsung:** set the patched Photos to *Unrestricted* battery use and keep it out of *Sleeping apps*, or backup may wait until you open the app.
- **The camera's thumbnail opens only the original Photos.** Pixel Camera sends the last shot to the app named `com.google.android.apps.photos` and nothing else; if that app is disabled it shows *Photos disabled*. Keep the original Photos enabled (its backup off) so the thumbnail works, or open the patched Photos yourself - your photos are saved either way.

## Moving charged items to free storage

On the **Make photos free** page (**Backup & storage** › **Make them free**), you can filter charged items by favourite status, album or file type, and export the filtered list with **Export CSV**. **Album diagnostics** reports unresolved memberships and sharing-only collections from the local library cache.

**Sort** orders the list by **Largest**, **Smallest**, **Newest** or **Oldest**. **Favourites**, **Albums** and **File type** each open a list of choices: favourites or non-favourites, items in any album, in no album or in one album, and each extension, such as HEIC or MP4. Items with unknown status are excluded when that filter is active. **Clear filters** turns them all off. Every count shows how many items that choice would list with the search and the other filters applied.

**Tick** selects the first 20, 50, 100 or more items in the current order, replacing any earlier selection, and shows their total size. It can also tick every shown item, untick the shown items or untick everything.

Before moving an original to Trash, Loki verifies that the uploaded copy is free, that the capture time matches to the second, and that photo or video resolution has not decreased. It also checks favourites, album memberships, and non-empty descriptions. Restoring these is supported on Photos `8.4.0.1038368332`; if Loki cannot preserve or verify them, it keeps the original. People tags are not copied. The resolution check does not compare compression or image detail at the same dimensions.

Before uploading, Loki also checks that the download is complete: it compares the byte count with the size reported for the file, and fully decodes each photo. For videos downloaded from Google, it requires the same length as the original (unless the download has exactly the original's byte count, which makes it the same file) and stops if the file is more than 10% smaller than the original, which usually means a converted video. A larger file, such as Google's processed version of a screen recording, is accepted when the length and resolution match. A video may be one pixel short of the original's size, because encoders round odd sizes. When Google only provides a different file for a video that was only in Google Photos, the move page shows a button for each check that stopped it: **Use Google's video** (smaller converted file), **Accept length** (different length) and **Accept resolution** (lower resolution). Each one retries only the videos stopped on that check and skips just that check for them. The free copy can then have lower quality than the original, or may not be the same video when the length differs, so look at it in Photos first. Loki still runs every other check (capture time, location, albums and so on) before moving the original to Trash, and you can restore it from Trash until you empty it.

**Pause** keeps the move paused, also after Photos restarts, until you tap **Continue**, **Retry stopped** or add more items. **Retry stopped** starts a stopped item over and removes its old staged file. If its earlier copy was already uploaded and counts against your storage, Loki asks you to move that copy to Trash first. Choosing an item again in **Make free** while it is in the list never adds it twice: an item still moving or already done is skipped, and a stopped item is retried like **Retry stopped**. **Clear done** removes only the items that finished successfully from the list and keeps the stopped ones. **Clear all** removes both, keeping the items still moving, and deletes stopped items' leftover files in the staging folder. On a long list, arrow buttons at the bottom right go to the top or the bottom of the list. If the original can no longer be found in Photos, and is not in Trash, Loki stops the item and keeps the free copy instead of finishing without checking the original's details.

Loki lists a shared album for an item only when you added it to that album. When another member added the same photo or video and you have a separate copy in your library, Loki does not list that album for your copy or add your free copy to it, and the member's entry stays in place. If you and another member both added the same photo or video to a shared album, Loki keeps the other member's entry and does not add your free copy to that album. It still restores your other album memberships. Shared-album membership does not determine whether your separate library copy counts against storage.

For photos and videos, Loki also checks that the original local capture time and UTC offset are preserved. For JPEGs on Android 11 and later, it writes those values to EXIF before uploading, except for JPEGs with a gain map such as Ultra HDR, whose EXIF is left unchanged. For videos, it sets the creation time in the file. If the uploaded copy has a different date, time or offset, Loki uses the Google Photos date edit on the free copy and verifies the synced result before moving the original to Trash. This correction is supported on Photos `8.4.0.1038368332` and does not re-encode the file.

Loki compares the locations shown in the cloud records, including estimates from Google Photos. When the original has coordinates and the free copy is missing them or differs, Loki uses the Google Photos location editor on Photos `8.4.0.1038368332` to set the original pin on the free copy. The pin keeps the place name Google Photos gives that spot. When the pin is just outside the area of the place Google names (within 5 km, for example on a coast or at the edge of a town), Loki uses that place's name and still sets the exact pin. When Google Photos has no place name for the spot, Loki waits a few minutes in case the free copy gets that exact pin from a sync, for example after an edit on another device, then keeps the original. It verifies the synced pin before moving the original to Trash. If the edit fails, the pin cannot be verified, or only the copy has a location, Loki keeps the original. **Retry stopped** rechecks the free copy once it has the original's exact pin. Choosing a place in **Edit location** in Photos sets that place's centre instead, so it does not match the original's pin.

Loki uses the filename stored by Google Photos when available. If it has no stored filename and no local filename to use, it generates a name from the capture date. Videos keep their extension, such as `.mov`, even when Google supplies an MP4 file, so Android does not rename the copy. If another staged file has the same name, Loki uses a separate folder so Android does not add a suffix. Loki removes these temporary folders once they are empty, including after a failed attempt, and checks for leftovers when **Backup & storage** opens after an app restart.

For cloud-only HEIC and HEIF photos on Photos `8.4.0.1038368332`, **Make free** and **Retry stopped** use the app's original-file download request and prefer an available HEIC or HEIF still. If Google only provides a JPEG, Loki uses the `.jpg` filename and adds a comment to distinguish the copy without re-encoding the image or its HDR gain map. Before moving the original to Trash, Loki also checks that the still's filename and exact resolution match and that any known Ultra HDR gain map is retained. The separate motion video of a Live Photo is not uploaded; it stays with the original in Trash.

For cloud PNGs, Loki requests the original PNG first. If Google only provides a JPEG, Loki keeps the base name and changes the extension to `.jpg`, without re-encoding Google's JPEG. It requires the exact resolution and verifies the filename, metadata and free storage before moving the old copy to Trash. A JPEG supplied by Google may differ from the PNG even at the same resolution.

When a photo's file is in a different format than its extension says, such as a JPEG named `.webp`, Android would add a second extension to the copy. Loki keeps the base name and uses the extension of the file's real format, such as `.jpg`, without changing the image. This includes a HEIC or HEIF photo saved as `.jpg`, which is named `.heic` or `.heif`.

Loki starts each upload as soon as Photos indexes its local copy. While waiting for the cloud copy, the report shows any queue, retry or failure status available from Google Photos. Once Google has confirmed a free copy, Loki can prepare up to six files at once, independently of uploads and quota checks, and keeps up to 1 GB (at most 200 items) in progress; a single larger item moves on its own.

## Questions

**Do I need MicroG?**
Yes. Install MicroG 8.0 or newer (`app.morphe.android.gms`) and sign in to the same Google account before opening the patched Photos. MicroG 7 and older is not used; 8.0 installs next to it and copies its accounts.

**Is the photo file changed?**
No. The camera still writes your real phone model into each photo's EXIF data; only the upload handshake reports a Pixel XL.

**Can the patched Photos replace the original, so the camera opens it?**
Not without root. The preinstalled Photos is signed by Google and lives in the system partition; Android refuses a copy signed with another key over it, and a patch inside the app cannot change that. The camera's secure-mode review only trusts Google's own Photos too.

## Patches

<!-- PATCHES_START -->
| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|---|---|---|
| **Backup doctor (Google Photos)** | Lists every photo and video on the phone that is not backed up and why, with Retry and Back up now. |  |
| **Clean shares (Google Photos)** | Photos you share go out without location and camera details, like MIUI's share. Your originals are not changed. |  |
| **MicroG support (Google Photos)** | Google sign-in and backup work through MicroG instead of Google Play services. MicroG must be signed in to the same Google account. |  |
| **Install next to the original (Google Photos)** | Installs as a separate app next to the original Photos. Needs MicroG support to sign in; turn backup off in the original Photos. |  |
| **Only real camera photos count as Camera** | Only DCIM/Camera counts as Camera, so screenshots and other DCIM folders become normal folders you choose to back up. |  |
| **Removable storage (Google Photos)** | Photos on an SD card or USB drive show in Photos but are not backed up, unless you switch it on in Loki settings. |  |
| **Storage audit (Google Photos)** | Shows what is free or charged in your library and moves charged items you pick to free storage. |  |
| **Unlimited backup (Pixel XL)** | Backs up original-quality photos for free by reporting the phone as a Pixel XL. Creations Google makes on its servers still use your storage. |  |
<!-- PATCHES_END -->
