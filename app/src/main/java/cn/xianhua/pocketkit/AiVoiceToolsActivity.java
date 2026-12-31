package cn.xianhua.pocketkit;

/**
 * Legacy 048/V01/V02 route kept so old shortcuts and pins still resolve.
 * The built-in OpenVoice voices are gone; this forwards safely to AvWorkbenchActivity.
 */
public final class AiVoiceToolsActivity extends VoiceToolsActivity {
    @Override protected void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        android.content.Intent forward = new android.content.Intent(this, AvWorkbenchActivity.class);
        String incomingId = getIntent().getStringExtra("tool_id");
        forward.putExtra("tool_id", "V01");
        if (incomingId != null && !incomingId.isEmpty()) {
            forward.putExtra("legacy_tool_id", incomingId);
        }
        forward.putExtra("title", ToolCatalog.name("V01", "影音工作台"));
        startActivity(forward);
        finish();
    }
}
