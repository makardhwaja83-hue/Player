# USB Vol Test — Aurora को "Direct" मोड सँगै प्रयोग गर्ने हार्डवेयर भोल्युम कन्ट्रोल

## पुष्टि भएको कुरा (तपाईंको descriptor dump बाट)

तपाईंको DAC (Realtek-based, VID=0x0BDA PID=0x4BD1, USB Audio Class **2.0**) को
Headphone बाटोमा **Feature Unit ID = 0x10** छ, जसले:
- **Mute** — host-programmable (read/write)
- **Volume** — Left र Right channel मा अलग-अलग host-programmable (read/write)

support गर्छ। यसको मतलब तपाईंको DAC ले साँच्चैको हार्डवेयर भोल्युम राख्छ, र यो भोल्युम
DAC भित्रैको चिपमा हुने भएकोले, Aurora को **Direct (bit-perfect)** मोडमा रहँदा पनि
(जहाँ Aurora आफैं audio data लाई केही छुँदैन) यो app ले सिधै Feature Unit लाई control
transfer पठाएर भोल्युम घटाउन/बढाउन सक्छ — bit-perfect transport नटुटी।

## यो app ले के गर्छ, के गर्दैन

**के गर्छ:** USB DAC पत्ता लगाएर त्यसको हार्डवेयर Feature Unit भेट्टाउँछ (UAC1 र UAC2
दुवै auto-detect गर्छ), र slider/mute switch मार्फत त्यो Feature Unit लाई सिधै भोल्युम
कमाण्ड पठाउँछ — Aurora वा अरू कुनै player ले बजाइरहेको बेला पनि छुट्टै काम गर्छ।

**के गर्दैन:** यो आफैं music player होइन — गीत बजाउँदैन, DSP/EQ छैन। त्यसैले प्रयोग
गर्ने तरिका यस्तो हो:

1. Aurora मा **Settings → Audio output → USB DAC output → Direct** मोड छान्नुहोस्
   (bit-perfect को लागि)।
2. यो **USB Vol Test** app छुट्टै खोलेर, एकपटक आफूलाई मनपर्ने भोल्युम तहमा मिलाउनुहोस्
   (DAC को हार्डवेयरमै बचत हुन्छ, phone बन्द/खोल्दा पनि कायम रहन सक्छ — DAC मा भर पर्छ)।
3. त्यसपछि Aurora मा फर्केर गीत सुन्नुहोस् — भोल्युम DAC हार्डवेयरमै सेट भइसकेको हुन्छ,
   Aurora ले त्यसमा केही छुँदैन (bit-perfect कायम रहन्छ)।
4. भोल्युम फेरि मिलाउनुपर्यो भने, यो app मा फर्केर स्लाइडर चलाउनुहोस्।

(भविष्यमा चाहे यसलाई widget/Quick Settings tile बनाएर Aurora बाहिरबाटै झट्ट खोल्न
मिल्ने बनाउन सकिन्छ — अहिले आधारभूत version हो।)

## Build गर्ने — GitHub Actions (cloud मा APK बन्छ)

यो project पहिल्यै GitHub Actions को लागि तयार छ (`.github/workflows/build-apk.yml`)।

1. https://github.com/signup मा account बनाउनुहोस् (नभए)।
2. नयाँ खाली repository बनाउनुहोस्।
3. यो zip extract गरेर भित्रका सबै फाइल/फोल्डर (`.github` लगायत — hidden फोल्डर
   देखाउन "Show hidden files" on गर्नुपर्ला) browser मा drag-and-drop गरेर "Commit" गर्नुहोस्।
4. **Actions** ट्याबमा build आफैं चल्छ (~५ मिनेट)। हरियो ✅ भएपछि **Artifacts** बाट
   `UsbVolTest-debug-apk` download गरी extract गर्नुहोस् — भित्र `app-debug.apk` हुन्छ।
5. त्यो APK फोनमा पठाएर install गर्नुहोस् ("Install from unknown sources" अनुमति दिनुपर्ला)।

## प्रयोग गर्ने

1. USB-C DAC फोनमा जोड्नुहोस्।
2. App खोली **Scan / Connect** थिच्नुहोस् -> USB permission allow गर्नुहोस्।
3. Log मा यस्तो देखिनुपर्छ:
   - `Feature Unit id=16 ... masterVol=false ch1Vol=true ch2Vol=true mute=true`
   - `Controlling: channel 1 + channel 2 (stereo pair)`
   - `Volume range (1/256 dB): min=... max=0`
4. स्लाइडर चलाउनुहोस् — आवाज तुरुन्तै बदलिनुपर्छ। Mute स्विचले पनि काम गर्नुपर्छ।
5. काम नगरे वा log मा फरक कुरा देखिए, पूरा log कपी गरी पठाइदिनुहोस् — त्यही अनुसार
   मिलाइदिन्छु।
