package me.rerere.rikkahub.data.orbis.theme

/** Synthetic guide/preview only. Never installs a theme into a user's library. */
internal fun themeInterfaceExample() = ThemePackage(name="星光与小猫 · 界面示例",
    interfaceTheme=ThemeInterface(surface=ThemeSurface(opacity=.85f,radius=18),
        drawer=ThemeSurface(opacity=.75f,radius=0),card=ThemeSurface(opacity=.65f,radius=16)),
    bubbles=ThemeBubbles(assistant=ThemeBubble(pattern="stars"),voiceAssistant=ThemeBubble(
        bg="#E7F0F6",shape="round",padding=6,opacity=.85f,pattern="dots",stickers=listOf(ThemeSticker(
            anchor="topEnd",size=48,drawing=ThemeDrawing(layers=listOf(
                ThemeVectorLayer("M 20 70 Q 15 48 30 42 L 30 22 L 46 32 L 64 30 L 77 20 L 80 44 Q 92 75 65 78 L 40 78 Z",fill="#718698"),
                ThemeVectorLayer("M 34 47 L 40 49 M 59 49 L 65 46 M 46 56 Q 50 60 54 56",stroke="#172536",strokeWidth=3f),
                ThemeVectorLayer("M 25 68 Q 4 68 12 48",stroke="#718698",strokeWidth=7f,
                    motion=ThemeMotion(durationMs=3500,frames=listOf(ThemeKeyframe(0f,rotation=-8f),ThemeKeyframe(1f,rotation=8f)))),
            ))))),
    )
)
