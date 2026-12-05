<img src="docs/icon/icon.png" alt="" width="96" align="right">

# fair-auto

Une alternative à Android Auto pour le **Fairphone 6 sous /e/OS**, sans services Google.
C'est un fork de [Graphene Auto](https://github.com/psychobarge/graphene-auto), lui-même
issu de [Gearslip](https://github.com/twinksoftware/Gearslip).

![Navigation et lecteur de musique sur l'écran de la voiture](docs/screenshots/navigation.png)

fair-auto parle directement le protocole Android Auto à la voiture, en USB ou sans fil,
sans aucun logiciel Google. Les applis de cartes, de musique et de messages y affichent
leur écran voiture, et l'appli ajoute son propre lecteur, les appels, la voix et un
navigateur web.

> [!WARNING]
> Logiciel **alpha**, bâti sur une base alpha. La connexion peut tomber, l'écran de la
> voiture peut geler. Faites les réglages à l'arrêt et gardez un autre moyen de navigation.

## Ce qui change par rapport à Graphene Auto

**Vie privée (moins de réseau)**

- **Pas de météo.** Votre position n'est plus envoyée à Open-Meteo.
- **Pas de paroles.** Plus aucune requête vers BetterLyrics, LRCLIB ni KuGou.

**Son et connexion à la voiture**

- **Son par l'appli : écran entier demandé directement.** Depuis Android 14, le partage
  ne proposait plus que « Une appli » ou « Tout l'écran », et seul le second capte le son
  de toutes les applis. fair-auto demande désormais l'écran entier d'emblée.
- **Un seul appareil dans la voiture.** fair-auto annonce le nom du téléphone (celui des
  réglages), au lieu du modèle, pour que la voiture n'affiche pas Android Auto et le
  Bluetooth comme deux appareils distincts.
- **Micro de la voiture pour les applis autorisées.** Un interrupteur par appli (coupé par
  défaut) ; une appli autorisée qui demande le micro via la Car App Library reçoit celui de
  la voiture, 16 kHz mono, une à la fois.
- **Connexion du mains libres au démarrage.** fair-auto demande au téléphone de monter le
  Bluetooth mains libres de la voiture quand la session s'ouvre, pour que les appels sortent dans
  la voiture sans manœuvre Bluetooth préalable. Au mieux : c'est un appel privilégié que certains
  systèmes refusent, et il ne bloque jamais la session. Réglable dans Réglages → Connexion.
- **Mélangeur à atténuation.** Marquez une appli comme « alerte » (l'icône d'avertissement à côté
  d'elle dans Applis) : fair-auto la capte à part et **baisse la musique quand elle sonne**, pour
  qu'un bip de radar ne soit pas noyé sous la musique. Deux jauges dans Réglages → Connexion règlent
  de combien la musique baisse et le volume de l'alerte. L'appli d'alerte doit être sur le canal
  multimédia. Au mieux : si le système n'autorise pas deux captures, fair-auto revient au flux unique
  (sans atténuation) et le note dans le journal.

**Mises à jour**

- **Depuis ce dépôt**, avec des APK signés par la clé de fair-auto. La vérification
  automatique reste désactivée par défaut.
- **Canal Alpha par défaut**, et le choix Stable / Alpha est de nouveau affiché dans les
  réglages. Chaque version sort en pré-version alpha.

**Développement**

- **Analyses CodeQL et Trivy retirées** : indisponibles sur un dépôt privé et sources de
  faux échecs. Seule la recette de publication est conservée.

Tout le reste vient de Graphene Auto et de Gearslip.

## Installation

1. Installez l'APK depuis [la page des versions](https://github.com/YnosNava/fair-auto/releases).
   Désinstallez d'abord Gearslip ou Graphene Auto s'ils sont présents : ils déclarent la
   même permission voiture, et Android refuse d'installer l'un quand l'autre est là.
2. Ouvrez-le. La configuration demande d'où vient le certificat Android Auto, puis
   chaque permission une par une.
3. Branchez le téléphone en USB à la voiture. Pour le sans-fil, appairez d'abord le
   téléphone en Bluetooth, puis touchez « Connect wirelessly ».

Ce fork signe ses APK avec sa propre clé : vérifiez l'empreinte avec
`apksigner verify --print-certs` contre celle publiée avec chaque version.

### Waze on the car screen

Waze accepts only Android Auto as a host. Patch it with [Morphe](https://morphe.software) to
let fair-auto in:

1. In Morphe, add the patch source
   [waze-gearslip-morphe-patch](https://github.com/VoltoxderEchte/waze-gearslip-morphe-patch).
2. Patch Waze (Morphe can start from the copy already installed) and apply **Allow Gearslip**,
   plus **Fix speed drops** if your phone has no Google Play services.
3. Set **Accepted hosts** to a custom value. The digest below is Graphene Auto's: for fair-auto,
   replace it with the SHA-256 digest of fair-auto's signing certificate.
   ```
   53564429a7261363830fe739421d192434ced3f82c51759cff6be51970e8dfb9,io.github.psychobarge.grapheneauto;4cc56ebdd13a54d260eca9b7e2b2ae6b30e2f225bfda8f508f0709edf084948b,app.seb3thehacker.gearslip
   ```
4. Uninstall the Play Store copy, install the patched one, and turn off its auto-update in
   the Play Store.

**For privacy**, also add the
[bearinmindcat/morphe-patches](https://github.com/bearinmindcat/morphe-patches) source and
apply its Waze patches **Remove telemetry**, **Hide ads**, and **Remove permissions**. Mixing
two sources needs Morphe's expert mode, and can fail on some phones: if it does, patch in two
passes, bearinmindcat first, then Allow Gearslip on the result. Pick a Waze version both
sources support, and skip **Change app name** if it renames the package.

### Radarbot et les avertisseurs

Pour que les bips et les voix d'un avertisseur de radars sortent dans la voiture quand le son
passe par fair-auto :

1. Dans Radarbot, ouvrez **Voix et son** et activez **« Utiliser le canal multimédia »**
   (diffuser le son via le canal multimédia au lieu du canal de navigation).
2. Laissez **« Lecture de l'audio via »** sur **Appareil par défaut**.

Sans cela, les alertes empruntent le canal navigation, qu'une appli ordinaire n'a pas le droit
de capter sous Android : elles resteraient sur le téléphone. Sur le canal multimédia, elles sont
captées vers la voiture comme la musique.

Revers : sur le canal multimédia, les alertes ne baissent plus la musique toutes seules. Si Radarbot
propose un réglage pour **atténuer le volume de la musique pendant les alertes**, activez-le.

## Accès réseau

L'appli ne se connecte que pour :

- **Les mises à jour**, sur les versions de ce dépôt. Désactivées par défaut.
- **Le certificat Android Auto**, si vous choisissez de télécharger celui du projet
  [aasdk](https://github.com/opencardev/aasdk).
- **Les modèles de voix**, téléchargés une fois depuis Hugging Face.
- **La carte de choix d'itinéraire**, dont les tuiles viennent d'OpenFreeMap.
- **Le navigateur web**, qui charge les pages que vous ouvrez, et ses listes anti-pub.

## Good to know

- **Music reaches the car over Bluetooth or through the app.** Setup asks which. Bluetooth
  is the default. Through the app, sound travels over the car connection and sounds a
  little clearer, but each drive Android asks you to share your screen, which is the only
  way an ordinary app can pass another app's audio along. The screen is never read.
- **Apps without a car screen** can still reach the car through a separate screen-sharing
  mode.
- **It works with [LIVI](https://github.com/f-io/LIVI),** the open-source head unit used in
  homemade car dashboards.

## Building

```
./gradlew :gearslip:assembleDebug
```

The APK lands at `build/fair-auto-debug.apk`.

A release build needs a signing key. Copy `keystore.properties.example` to
`keystore.properties`, fill in your own values, and run
`./gradlew :gearslip:assembleRelease`. Git ignores both the properties file and the
keystore.

[docs/BUILDING_APPS.md](docs/BUILDING_APPS.md) specifies how to write apps it can render.

## Crédits

fair-auto est une version modifiée de [Graphene Auto](https://github.com/psychobarge/graphene-auto)
par psychobarge, elle-même issue de [Gearslip](https://github.com/twinksoftware/Gearslip)
par Twink Software LLC et ses contributeurs. Presque tout le code est le leur. Signalez
les problèmes de ce fork [ici](https://github.com/YnosNava/fair-auto/issues), pas en amont.

Sa connaissance du protocole Android Auto vient de projets libres comme
[aasdk](https://github.com/opencardev/aasdk) et open-android-auto. Il ne contient aucun
code Android Auto de Google et n'est livré avec aucun certificat.

## Trademarks

Android, Android Auto, Google Messages, and Waze are trademarks of Google LLC. Spotify is
a trademark of Spotify AB. Gearslip is a name of Twink Software LLC. Fairphone is a trademark of Fairphone B.V. This project is not
affiliated with, endorsed by, or sponsored by any of them.

## License

AGPL-3.0, see [LICENSE](LICENSE).
Copyright (C) 2026 Twink Software LLC and contributors.
Modifications copyright (C) 2026 psychobarge.
