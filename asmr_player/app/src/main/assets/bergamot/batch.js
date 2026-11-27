export async function translateTexts(translator, texts, from, to) {
  const output = new Array(texts.length).fill("");
  const request = async (text) => {
    const response = await translator.translate({
      from,
      to,
      text,
      html: false,
      qualityScores: false,
    });
    return response && response.target ? String(response.target.text || "") : "";
  };
  try {
    const responses = await Promise.all(texts.map(request));
    responses.forEach((value, index) => {
      output[index] = value;
    });
    if (responses.every((value) => value !== "")) return output;
  } catch (_) {
  }
  for (let index = 0; index < texts.length; index += 1) {
    try {
      output[index] = await request(texts[index]);
    } catch (_) {
      output[index] = "";
    }
  }
  return output;
}
