//    Openbravo POS is a point of sales application designed for touch screens.
//    Copyright (C) 2007-2009 Openbravo, S.L.
//    http://www.openbravo.com/product/pos
//
//    This file is part of Openbravo POS.
//
//    Openbravo POS is free software: you can redistribute it and/or modify
//    it under the terms of the GNU General Public License as published by
//    the Free Software Foundation, either version 3 of the License, or
//    (at your option) any later version.
//
//    Openbravo POS is distributed in the hope that it will be useful,
//    but WITHOUT ANY WARRANTY; without even the implied warranty of
//    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
//    GNU General Public License for more details.
//
//    You should have received a copy of the GNU General Public License
//    along with Openbravo POS.  If not, see <http://www.gnu.org/licenses/>.

package com.openbravo.pos.util;

import java.awt.Component;
import java.io.UnsupportedEncodingException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.swing.ImageIcon;
import javax.swing.JOptionPane;
import com.openbravo.beans.JPasswordDialog;
import com.openbravo.pos.forms.AppLocal;

import java.util.Base64;

public class Hashcypher {

    /** Creates a new instance of Hashcypher */
    public Hashcypher() {
    }

    public static boolean authenticate(String sPassword, String sHashPassword) {
        if (sHashPassword == null || sHashPassword.equals("") || sHashPassword.startsWith("empty:")) {
            return sPassword == null || sPassword.equals("");
        } else if (sHashPassword.startsWith("pbkdf2:")) {
            return verifyPbkdf2(sPassword, sHashPassword);
        } else if (sHashPassword.startsWith("sha1:")) {
            return sHashPassword.equals(hashSha1(sPassword));
        } else if (sHashPassword.startsWith("plain:")) {
            return sHashPassword.equals("plain:" + sPassword);
        } else {
            return sHashPassword.equals(sPassword);
        }
    }

    public static String hashString(String sPassword) {
        if (sPassword == null || sPassword.isEmpty()) {
            return "empty:";
        }

        try {
            // 1. Générer un sel aléatoire de 16 octets
            SecureRandom random = new SecureRandom();
            byte[] salt = new byte[16];
            random.nextBytes(salt);

            // 2. Paramètres PBKDF2 (100 000 itérations, clé de 256 bits)
            int iterations = 100000;
            PBEKeySpec spec = new PBEKeySpec(sPassword.toCharArray(), salt, iterations, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] hash = skf.generateSecret(spec).getEncoded();

            // 3. Formater : pbkdf2:iterations:selBase64:hashBase64
            String saltB64 = Base64.getEncoder().encodeToString(salt);
            String hashB64 = Base64.getEncoder().encodeToString(hash);

            return "pbkdf2:" + iterations + ":" + saltB64 + ":" + hashB64;

        } catch (NoSuchAlgorithmException | InvalidKeySpecException e) {
            // Ne jamais retourner "plain:" en cas d'erreur
            throw new RuntimeException("Erreur critique lors du hachage du mot de passe", e);
        }
    }

    private static boolean verifyPbkdf2(String sPassword, String storedHash) {
        if (sPassword == null) return false;
        try {
            String[] parts = storedHash.split(":");
            if (parts.length != 4) return false;

            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] originalHash = Base64.getDecoder().decode(parts[3]);

            PBEKeySpec spec = new PBEKeySpec(sPassword.toCharArray(), salt, iterations, originalHash.length * 8);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            byte[] testHash = skf.generateSecret(spec).getEncoded();

            return MessageDigest.isEqual(originalHash, testHash);
        } catch (Exception e) {
            return false;
        }
    }

    // Conservé uniquement pour la rétrocompatibilité avec les anciens mots de passe
    private static String hashSha1(String sPassword) {
        if (sPassword == null || sPassword.equals("")) {
            return "empty:";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(sPassword.getBytes("UTF-8"));
            byte[] res = md.digest();
            return "sha1:" + StringUtils.byte2hex(res);
        } catch (NoSuchAlgorithmException | UnsupportedEncodingException e) {
            return "";
        }
    }

    public static String changePassword(Component parent) {
        // Show the changePassword dialogs but do not check the old password

        String sPassword = JPasswordDialog.showEditPassword(parent,
                AppLocal.getIntString("Label.Password"),
                AppLocal.getIntString("label.passwordnew"),
                new ImageIcon(Hashcypher.class.getResource("/com/openbravo/images/password.png")));
        if (sPassword != null) {
            String sPassword2 = JPasswordDialog.showEditPassword(parent,
                    AppLocal.getIntString("Label.Password"),
                    AppLocal.getIntString("label.passwordrepeat"),
                    new ImageIcon(Hashcypher.class.getResource("/com/openbravo/images/password.png")));
            if (sPassword2 != null) {
                if (sPassword.equals(sPassword2)) {
                    return Hashcypher.hashString(sPassword);
                } else {
                    JOptionPane.showMessageDialog(parent, AppLocal.getIntString("message.changepassworddistinct"),
                            AppLocal.getIntString("message.title"), JOptionPane.WARNING_MESSAGE);
                }
            }
        }

        return null;
    }

    public static String changePassword(Component parent, String sOldPassword) {

        String sPassword = JPasswordDialog.showEditPassword(parent,
                AppLocal.getIntString("Label.Password"),
                AppLocal.getIntString("label.passwordold"),
                new ImageIcon(Hashcypher.class.getResource("/com/openbravo/images/password.png")));
        if (sPassword != null) {
            if (Hashcypher.authenticate(sPassword, sOldPassword)) {
                return changePassword(parent);
            } else {
                JOptionPane.showMessageDialog(parent, AppLocal.getIntString("message.BadPassword"),
                        AppLocal.getIntString("message.title"), JOptionPane.WARNING_MESSAGE);
            }
        }
        return null;
    }
}
